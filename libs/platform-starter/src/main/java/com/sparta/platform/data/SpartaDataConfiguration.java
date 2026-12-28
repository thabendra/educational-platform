package com.sparta.platform.data;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import com.sparta.platform.config.SpartaEnvironmentPostProcessor;
import com.sparta.platform.config.SpartaServiceProperties;
import com.zaxxer.hikari.HikariDataSource;

import io.lettuce.core.TimeoutOptions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Database and Redis rules for services that have them (PLT-01). The pool size, connect timeouts and
 * statement timeout themselves are set as properties by SpartaEnvironmentPostProcessor.
 */
@AutoConfiguration
public class SpartaDataConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HikariDataSource.class)
    static class Pool {

        /**
         * <ul>
         *   <li>Checking a pooled connection takes less than the connect timeout, so a request whose
         *       database is down fails within shared.service.db-connect-timeout-ms (503, AC-2).</li>
         *   <li>A socket timeout backstop for a database that hangs without closing connections: longer
         *       than the longest statement (job-statement-timeout-ms) plus the connect timeout, so
         *       PostgreSQL's own statement_timeout always ends a slow query first.</li>
         * </ul>
         */
        @Bean
        static BeanPostProcessor spartaHikariTimeouts(ObjectProvider<SpartaServiceProperties> settings) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessBeforeInitialization(Object bean, String beanName) {
                    if (bean instanceof HikariDataSource hikari) {
                        if (hikari.getConnectionTimeout() > 0
                                && hikari.getValidationTimeout() >= hikari.getConnectionTimeout()) {
                            hikari.setValidationTimeout(hikari.getConnectionTimeout() / 2);
                        }
                        SpartaServiceProperties s = settings.getObject();
                        long backstopMs = s.jobStatementTimeoutMs() + s.dbConnectTimeoutMs();
                        if (hikari.getDataSourceProperties().getProperty("socketTimeout") == null) {
                            hikari.addDataSourceProperty("socketTimeout",
                                    String.valueOf(TimeUnit.MILLISECONDS.toSeconds(backstopMs) + 1));
                        }
                    }
                    return bean;
                }
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({TimeoutOptions.class, LettuceClientOptionsBuilderCustomizer.class})
    static class Redis {

        /**
         * Every Redis command gives up after shared.service.redis-command-timeout-ms (503, never a long wait).
         * Getting the connection has the longer spring.data.redis.timeout (the connect timeout), so a cold start
         * does not fail the first request.
         */
        @Bean
        LettuceClientOptionsBuilderCustomizer spartaRedisCommandTimeout(
                ObjectProvider<SpartaServiceProperties> settings) {
            return options -> options.timeoutOptions(
                    TimeoutOptions.enabled(Duration.ofMillis(settings.getObject().redisCommandTimeoutMs())));
        }
    }

    /**
     * Migrate-only mode (SPARTA_MIGRATE_ONLY=true): the Flyway Job of the Helm chart starts the service's
     * own image with the migration user; Flyway runs during start-up, then the process exits.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = SpartaEnvironmentPostProcessor.MIGRATE_ONLY, havingValue = "true")
    static class MigrateOnly {

        private static final Logger log = LoggerFactory.getLogger(MigrateOnly.class);

        @Bean
        ApplicationRunner spartaExitAfterMigration(ApplicationContext context) {
            return args -> {
                log.atInfo().addKeyValue("event", "migration.finished").log("migration.finished");
                SpringApplication.exit(context);
            };
        }
    }
}
