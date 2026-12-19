package com.sparta.platform.outbox;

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

import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Switches the outbox on in every service that has this library and a database (PLT-04): the
 * {@link Outbox} writer, the relay that sends its rows (when the AWS clients exist), the outbox metrics and the
 * nightly purges of published and given-up rows. Settings come from {@link OutboxProperties}.
 *
 * <p>Off in migrate-only mode (the Flyway Job of PLT-01). The outbox table comes from classpath:db/outbox,
 * which the platform starter adds to Flyway's locations when this library is present.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "com.sparta.platform.json.SpartaJsonConfiguration",
        "io.awspring.cloud.autoconfigure.sns.SnsAutoConfiguration",
        "io.awspring.cloud.autoconfigure.sqs.SqsAutoConfiguration",
        "io.awspring.cloud.autoconfigure.ses.SesAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"})
@ConditionalOnBean({NamedParameterJdbcTemplate.class, PlatformTransactionManager.class})
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
@EnableConfigurationProperties(OutboxProperties.class)
public class OutboxAutoConfiguration {

    /** The AWS account of the service's topics and queues: 000000000000 on LocalStack. */
    static final String ACCOUNT_ID = "sparta.aws.account-id";

    @Bean
    @ConditionalOnMissingBean
    Outbox spartaOutbox(NamedParameterJdbcTemplate jdbc, @Qualifier(SpartaJsonConfiguration.LENIENT) JsonMapper mapper,
            OutboxProperties settings) {
        return new Outbox(jdbc, mapper, settings.maxPayloadBytes());
    }

    /** outbox_* metrics, with the waiting-rows gauges read from the database. */
    @Bean
    @ConditionalOnMissingBean
    OutboxMetrics spartaOutboxMetrics(ObjectProvider<MeterRegistry> registry, NamedParameterJdbcTemplate jdbc) {
        return new OutboxMetrics(registry.getIfAvailable(SimpleMeterRegistry::new)).withGauges(jdbc);
    }

    /** AC-9: published rows are deleted after published-retention-days, nightly, in batches (PLT-07). */
    @Bean
    PurgeRegistration spartaOutboxPurge(Environment environment, OutboxProperties settings) {
        return publishedPurge(service(environment), settings.publishedRetention());
    }

    /** Given-up email rows hold an address: deleted after the same retention, never kept forever (K2). */
    @Bean
    PurgeRegistration spartaOutboxFailedEmailsPurge(Environment environment, OutboxProperties settings) {
        return failedEmailsPurge(service(environment), settings.publishedRetention());
    }

    /** Unpublished rows never match: published_at IS NULL is never older than anything. */
    static PurgeRegistration publishedPurge(String service, Duration retention) {
        return PurgeJob.register(service + ".purge-outbox", "outbox", "published_at", retention, "");
    }

    static PurgeRegistration failedEmailsPurge(String service, Duration retention) {
        return PurgeJob.register(service + ".purge-failed-emails", "outbox", "failed_at", retention, "");
    }

    /** Job names start with the service (PLT-07): spring.application.name, e.g. account. */
    private static String service(Environment environment) {
        return environment.getRequiredProperty("spring.application.name");
    }

    /** The sender, when the SNS and SQS clients exist (Spring Cloud AWS makes them from spring.cloud.aws.*). */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean({SnsClient.class, SqsAsyncClient.class})
    static class Sending {

        @Bean
        @ConditionalOnMissingBean
        OutboxSender spartaOutboxSender(SnsClient sns, SqsAsyncClient sqs, ObjectProvider<SesClient> ses,
                @Qualifier(SpartaJsonConfiguration.LENIENT) JsonMapper mapper, OutboxProperties settings,
                OutboxMetrics metrics, ObjectProvider<OpenTelemetry> openTelemetry, Environment environment) {
            String accountId = environment.getProperty(ACCOUNT_ID);
            if (accountId == null || accountId.isBlank()) {
                // An environment fact, not a tunable value: set per environment (Helm values), never defaulted.
                throw new IllegalStateException("missing setting " + ACCOUNT_ID + " (SPARTA_AWS_ACCOUNT_ID)");
            }
            // Email rows only in services that send emails (Account): without a sender address they are refused
            // with a reason naming the setting, and services without emails don't need it.
            SesClient sesClient = ses.getIfAvailable();
            OutboxEmails emails = sesClient == null ? null : new OutboxEmails(sesClient, mapper,
                    environment.getProperty(OutboxEmails.FROM_SETTING), settings.publishTimeout());
            return new OutboxSender(sns, sqs, emails, new OutboxMessages(mapper),
                    sns.serviceClientConfiguration().region().id(), accountId, settings.publishTimeout(), metrics,
                    // The Java agent (PLT-08) fills the global OpenTelemetry; without it tracing does nothing.
                    new OutboxTracing(openTelemetry.getIfAvailable(GlobalOpenTelemetry::get)));
        }

        @Bean
        @ConditionalOnMissingBean
        OutboxStore spartaOutboxStore(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions) {
            return new OutboxStore(jdbc, transactions);
        }

        /** Runs on every pod; sparta.outbox.enabled=false switches it off (default on in sending services). */
        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(name = "sparta.outbox.enabled", havingValue = "true", matchIfMissing = true)
        OutboxRelay spartaOutboxRelay(OutboxStore store, OutboxSender sender, OutboxProperties settings,
                OutboxMetrics metrics) {
            return new OutboxRelay(store, sender, settings, metrics);
        }
    }
}
