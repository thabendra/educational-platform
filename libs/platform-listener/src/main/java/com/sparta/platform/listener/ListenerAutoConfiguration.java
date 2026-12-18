package com.sparta.platform.listener;

import java.time.Duration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.sparta.platform.jobs.PurgeJob;
import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.platform.json.SpartaJsonConfiguration;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Switches the listener base on in every service that has this library and a database (PLT-05): every
 * {@link SpartaListener} is found at start-up, and one poller per queue receives its messages, each handled at most
 * once per eventId in its own transaction. Settings come from {@link ListenerProperties} and events.yaml.
 *
 * <p>Off in migrate-only mode (the Flyway Job of PLT-01). The processed_events table comes from classpath:db/listener,
 * which the platform starter adds to Flyway's locations when this library is present.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "com.sparta.platform.json.SpartaJsonConfiguration",
        "io.awspring.cloud.autoconfigure.sqs.SqsAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"})
@ConditionalOnBean({NamedParameterJdbcTemplate.class, PlatformTransactionManager.class})
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
@EnableConfigurationProperties(ListenerProperties.class)
public class ListenerAutoConfiguration {

    /**
     * Static: a BeanPostProcessor is made before the other beans; it collects every handler as beans are made and checks
     * it against events.yaml (AC-11).
     */
    @Bean
    static ListenerRegistry spartaListenerRegistry(Environment environment) {
        return new ListenerRegistry(QueueContract.load(), environment.getProperty("spring.application.name"));
    }

    @Bean
    @ConditionalOnMissingBean
    QueueContract spartaQueueContract() {
        return QueueContract.load();
    }

    @Bean
    @ConditionalOnMissingBean
    MessageHandling spartaMessageHandling(ListenerRegistry registry, QueueContract contract,
            NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions, ListenerProperties settings,
            @Qualifier(SpartaJsonConfiguration.LENIENT) JsonMapper mapper, ObjectProvider<MeterRegistry> meters,
            ObjectProvider<OpenTelemetry> openTelemetry, Environment environment) {
        var runner = new HandlerRunner(transactions, new ProcessedEvents(jdbc), settings.handlerTimeout());
        Integer linkAfter = environment.getProperty(TRACE_LINK_AFTER, Integer.class);
        if (linkAfter == null || linkAfter <= 0) {
            throw new IllegalStateException("missing or wrong setting " + TRACE_LINK_AFTER + ": " + linkAfter);
        }
        // The Java agent (PLT-08) fills the global OpenTelemetry; without it there are no spans.
        var tracing = new ListenerTracing(openTelemetry.getIfAvailable(GlobalOpenTelemetry::get),
                Duration.ofSeconds(linkAfter));
        return new MessageHandling(new ListenerDispatcher(registry, runner, mapper, tracing), contract,
                new ListenerMetrics(meters.getIfAvailable(SimpleMeterRegistry::new)));
    }

    /** Events older than this start a new trace with a link instead of a child span (PLT-08). */
    static final String TRACE_LINK_AFTER = "sparta.observability.trace-link-after-sec";

    /**
     * AC-10: processed_events rows are deleted after shared.processed-events.retention-days (15, longer than SQS keeps
     * any message), nightly, in batches (PLT-07).
     */
    @Bean
    PurgeRegistration spartaProcessedEventsPurge(Environment environment) {
        Integer days = environment.getProperty(RETENTION, Integer.class);
        if (days == null || days <= 0) {
            throw new IllegalStateException("missing or wrong setting " + RETENTION + ": " + days);
        }
        return processedEventsPurge(environment.getRequiredProperty("spring.application.name"), Duration.ofDays(days));
    }

    static final String RETENTION = "sparta.processed-events.retention-days";

    /** Job names start with the service (PLT-07), e.g. chat.purge-processed-events. */
    static PurgeRegistration processedEventsPurge(String service, Duration retention) {
        return PurgeJob.register(service + ".purge-processed-events", "processed_events", "processed_at", retention,
                "");
    }

    /** The pollers, when the SQS client exists (Spring Cloud AWS makes it from spring.cloud.aws.*). */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(SqsAsyncClient.class)
    static class Receiving {

        @Bean
        @ConditionalOnMissingBean
        ListenerContainers spartaListenerContainers(ListenerRegistry registry, QueueContract contract,
                MessageHandling handling, SqsAsyncClient sqs, ListenerProperties settings, Environment environment) {
            return new ListenerContainers(registry, contract, handling, sqs, settings,
                    sqs.serviceClientConfiguration().region().id(), environment.getProperty("sparta.aws.account-id"));
        }
    }
}
