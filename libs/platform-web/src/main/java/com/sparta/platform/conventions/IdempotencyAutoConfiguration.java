package com.sparta.platform.conventions;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.aop.Advisor;
import org.springframework.aop.support.ComposablePointcut;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.RootClassFilter;
import org.springframework.aop.support.annotation.AnnotationMethodMatcher;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

import io.grpc.BindableService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * Idempotency (CON-04) in every service with platform-web.
 *
 * <ul>
 *   <li>The record store and the runner, in services with a database (not the gateway or the BFF); off in
 *       migrate-only mode (the Flyway Job of PLT-01). The idempotency_record table comes from classpath:db/web, which
 *       the platform starter adds to Flyway's locations. The daily purge is {@link IdempotencyPurgeAutoConfiguration}.
 *   </li>
 *   <li>{@link Idempotent} on REST handlers ({@link RestIdempotency}) and gRPC methods ({@link GrpcIdempotency}),
 *       outside the method's own transaction.</li>
 *   <li>A start-up check of every {@code @Idempotent} method, so a mistake stops the service instead of a request
 *       failing later.</li>
 * </ul>
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "com.sparta.platform.json.SpartaJsonConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration",
        "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration"})
public class IdempotencyAutoConfiguration {

    static final String REDIS_STORE = "spartaRedisIdempotencyStore";
    static final String REDIS_TEMPLATE = "org.springframework.data.redis.core.StringRedisTemplate";

    /** Before the transaction interceptor (lowest precedence), so a handler's @Transactional joins this one. */
    static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

    @Bean
    @ConditionalOnBean({NamedParameterJdbcTemplate.class, PlatformTransactionManager.class})
    @ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
    @ConditionalOnMissingBean
    IdempotencyStore spartaIdempotencyStore(NamedParameterJdbcTemplate jdbc) {
        return new IdempotencyStore(jdbc);
    }

    /** With the database store, the Redis store, or both; @Idempotent says which one each operation uses. */
    @Bean
    @ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
    @ConditionalOnMissingBean
    IdempotentRunner spartaIdempotentRunner(ObjectProvider<IdempotencyStore> store,
            ObjectProvider<PlatformTransactionManager> transactions, ObjectProvider<RedisIdempotencyStore> redis,
            JsonMapper json, ObjectProvider<MeterRegistry> meters) {
        IdempotencyStore database = store.getIfAvailable();
        return new IdempotentRunner(database, database == null ? null : transactions.getObject(),
                redis.getIfAvailable(), json, meters.getIfAvailable(SimpleMeterRegistry::new));
    }

    /**
     * The Redis store, in services with Redis (spring-data-redis is theirs to add). Its own class, so a service
     * without Redis never loads a class that names it.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = REDIS_TEMPLATE)
    @ConditionalOnBean(type = REDIS_TEMPLATE)
    @ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
    static class Redis {

        @Bean(REDIS_STORE)
        @ConditionalOnMissingBean
        RedisIdempotencyStore spartaRedisIdempotencyStore(StringRedisTemplate redis, JsonMapper json,
                Environment environment) {
            Integer hours = environment.getProperty(IdempotencyPurgeAutoConfiguration.RETENTION, Integer.class);
            if (hours == null || hours <= 0) {
                throw new IllegalStateException("missing or wrong setting " + IdempotencyPurgeAutoConfiguration.RETENTION
                        + ": " + hours);
            }
            return new RedisIdempotencyStore(redis, json, Duration.ofHours(hours));
        }
    }

    /**
     * Wraps @Idempotent methods of controllers. Static and infrastructure: made before other beans and picked up by
     * Spring's own proxy creator; the runner and the mapper are only looked up on the first request.
     */
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Advisor spartaIdempotentRestAdvisor(ObjectProvider<IdempotentRunner> runner,
            ObjectProvider<JsonMapper> json) {
        var advisor = new DefaultPointcutAdvisor(new AnnotationMatchingPointcut(Controller.class, Idempotent.class,
                true), new RestIdempotency(runner, json));
        advisor.setOrder(ORDER);
        return advisor;
    }

    /** Wraps @Idempotent methods of gRPC service implementations, the same way. */
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Advisor spartaIdempotentGrpcAdvisor(ObjectProvider<IdempotentRunner> runner,
            ObjectProvider<JsonMapper> json) {
        var pointcut = new ComposablePointcut(new RootClassFilter(BindableService.class))
                .intersection(new AnnotationMethodMatcher(Idempotent.class, true));
        var advisor = new DefaultPointcutAdvisor(pointcut, new GrpcIdempotency(runner, json));
        advisor.setOrder(ORDER);
        return advisor;
    }

    /** Not in migrate-only mode: the Flyway Job starts the service without the store, only to migrate. */
    @Bean
    @ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
    static SmartInitializingSingleton spartaIdempotentCheck(ListableBeanFactory beans) {
        return () -> {
            List<String> problems = problems(beans);
            if (!problems.isEmpty()) {
                throw new IllegalStateException("@Idempotent can't work here: " + String.join("; ", problems));
            }
        };
    }

    /** Every @Idempotent method of the context's beans that can't work, with the reason. */
    static List<String> problems(ListableBeanFactory beans) {
        boolean database = beans.getBeanNamesForType(IdempotencyStore.class, false, false).length > 0;
        boolean redis = beans.containsBean(REDIS_STORE);
        boolean purge = beans.containsBean("spartaIdempotencyPurge");
        List<String> problems = new ArrayList<>();
        for (String name : beans.getBeanDefinitionNames()) {
            Class<?> type = beans.getType(name, false);
            if (type == null) {
                continue;
            }
            Class<?> user = ClassUtils.getUserClass(type);
            ReflectionUtils.doWithMethods(user, method -> {
                Idempotent idempotent = AnnotatedElementUtils.findMergedAnnotation(method, Idempotent.class);
                if (idempotent != null) {
                    String problem = problem(user, method, idempotent, database, redis, purge);
                    if (problem != null) {
                        problems.add(user.getSimpleName() + "." + method.getName() + " " + problem);
                    }
                }
            });
        }
        return problems;
    }

    private static String problem(Class<?> type, Method method, Idempotent idempotent, boolean database,
            boolean redis, boolean purge) {
        String scope = idempotent.scope();
        if (scope == null || scope.isBlank() || scope.length() > IdempotencyRecord.MAX_SCOPE) {
            return "needs a scope of 1 to " + IdempotencyRecord.MAX_SCOPE + " characters";
        }
        boolean rest = AnnotatedElementUtils.hasAnnotation(type, Controller.class);
        boolean grpc = BindableService.class.isAssignableFrom(type);
        if (!rest && !grpc) {
            return "is neither a REST handler nor a gRPC method; @Idempotent works on @RestController methods and "
                    + "gRPC service implementations";
        }
        if (idempotent.store() == Idempotent.Store.REDIS) {
            if (!redis) {
                return "uses store REDIS, but the service has no Redis (spring-boot-starter-data-redis)";
            }
        } else if (!database) {
            return "uses store DATABASE, but the service has no database";
        } else if (!purge) {
            return "uses store DATABASE, but the service has no libs/platform-jobs to purge idempotency_record daily";
        }
        return rest ? RestIdempotency.problem(method) : GrpcIdempotency.problem(method);
    }
}
