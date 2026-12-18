package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * When the sender is made (PLT-04 sub-problem 3). No database or AWS call happens here: the beans are only
 * made. The account id is an environment fact (SPARTA_AWS_ACCOUNT_ID), so a missing one stops start-up.
 */
class OutboxSendingAutoConfigurationTest {

    private static final String[] SETTINGS = {
            "sparta.outbox.poll-interval-ms=200", "sparta.outbox.batch-size=100",
            "sparta.outbox.publish-timeout-ms=2000", "sparta.outbox.lease-sec=30",
            "sparta.outbox.retry-backoff-max-ms=5000", "sparta.outbox.alert-age-sec=60",
            "sparta.outbox.max-payload-bytes=65536", "sparta.outbox.published-retention-days=7",
            "sparta.outbox.email-retry-minutes=1,5,30,60", "sparta.outbox.email-give-up-hours=24",
            "spring.application.name=test",
            "spring.datasource.url=jdbc:postgresql://localhost:1/none",
            // The relay starts with the context and polls a database that isn't there: fail fast, stop fast.
            "spring.datasource.hikari.connection-timeout=250",
            "spring.cloud.aws.region.static=eu-west-1", "spring.cloud.aws.endpoint=http://localhost:4566",
            "spring.cloud.aws.credentials.access-key=test", "spring.cloud.aws.credentials.secret-key=test"};

    private static final Class<?>[] DATABASE = {
            org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class,
            org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration.class,
            org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration.class,
            org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration.class,
            com.sparta.platform.json.SpartaJsonConfiguration.class};

    private static final Class<?>[] AWS = {
            io.awspring.cloud.autoconfigure.core.AwsAutoConfiguration.class,
            io.awspring.cloud.autoconfigure.core.CredentialsProviderAutoConfiguration.class,
            io.awspring.cloud.autoconfigure.core.RegionProviderAutoConfiguration.class,
            io.awspring.cloud.autoconfigure.sns.SnsAutoConfiguration.class,
            io.awspring.cloud.autoconfigure.sqs.SqsAutoConfiguration.class,
            io.awspring.cloud.autoconfigure.ses.SesAutoConfiguration.class};

    private ApplicationContextRunner service(Class<?>[]... parts) {
        var classes = new java.util.ArrayList<Class<?>>();
        for (Class<?>[] part : parts) {
            classes.addAll(java.util.List.of(part));
        }
        classes.add(OutboxAutoConfiguration.class);
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(classes.toArray(Class<?>[]::new)))
                .withPropertyValues(SETTINGS);
    }

    @Test
    void aServiceWithAwsAndItsAccountIdGetsTheSender() {
        service(DATABASE, AWS).withPropertyValues("sparta.aws.account-id=000000000000").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(Outbox.class).hasSingleBean(OutboxSender.class)
                    .hasSingleBean(OutboxStore.class).hasSingleBean(OutboxRelay.class);
            assertThat(context.getBean(OutboxRelay.class).isRunning()).isTrue();
            assertThat(context).hasSingleBean(OutboxMetrics.class);
            // The two nightly purges, named after the service (spring.application.name=test here).
            assertThat(context.getBeansOfType(com.sparta.platform.jobs.PurgeRegistration.class).values())
                    .extracting(com.sparta.platform.jobs.PurgeRegistration::name)
                    .containsExactlyInAnyOrder("test.purge-outbox", "test.purge-failed-emails");
        });
    }

    @Test
    void theRelayCanBeSwitchedOff() {
        service(DATABASE, AWS).withPropertyValues("sparta.aws.account-id=000000000000", "sparta.outbox.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(OutboxSender.class).doesNotHaveBean(OutboxRelay.class);
                });
    }

    @Test
    void aMissingAccountIdStopsStartUpNamingIt() {
        service(DATABASE, AWS).run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                .hasMessage("missing setting sparta.aws.account-id (SPARTA_AWS_ACCOUNT_ID)"));
    }

    @Test
    void withoutTheAwsClientsThereIsAWriterButNoSender() {
        service(DATABASE).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(Outbox.class).doesNotHaveBean(OutboxSender.class)
                    .doesNotHaveBean(OutboxRelay.class);
        });
    }
}
