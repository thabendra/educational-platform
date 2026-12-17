package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * When the jobs library switches itself on (PLT-07). No database connection is opened here: the beans
 * are only made, never started on a schedule (the jobs are a nightly cron).
 */
class JobsAutoConfigurationTest {

    private static final String[] SETTINGS = {
            "sparta.jobs.lease-sec=60", "sparta.jobs.renew-every-sec=20", "sparta.jobs.start-jitter-max-sec=300",
            "sparta.purge.batch-size=1000", "sparta.purge.pause-ms=100", "sparta.purge.daily-cron=0 0 2 * * *",
            "sparta.purge.max-run-minutes=60", "sparta.service.job-statement-timeout-ms=60000",
            "management.endpoints.web.exposure.include=jobs",
            "spring.datasource.url=jdbc:postgresql://localhost:1/none"};

    private final ApplicationContextRunner withDatabase = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class,
                    org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration.class,
                    org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration.class,
                    JobsAutoConfiguration.class))
            .withPropertyValues(SETTINGS);

    @Test
    void aServiceWithADatabaseGetsTheLockTheSchedulerTheMetricsAndTheEndpoint() {
        withDatabase.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JobLock.class).hasSingleBean(PurgeRunner.class)
                    .hasSingleBean(JobMetrics.class).hasSingleBean(JobScheduler.class)
                    .hasSingleBean(JobsEndpoint.class);
        });
    }

    @Test
    void theEndpointIsMadeOnlyWhenItIsExposed() {
        withDatabase.withPropertyValues("management.endpoints.web.exposure.include=health").run(context -> {
            assertThat(context).hasSingleBean(JobScheduler.class);
            assertThat(context).doesNotHaveBean(JobsEndpoint.class);
        });
    }

    @Test
    void aServiceWithoutADatabaseGetsNothing() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JobsAutoConfiguration.class))
                .withPropertyValues(SETTINGS)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(JobLock.class).doesNotHaveBean(JobScheduler.class);
                });
    }

    @Test
    void theMigrateOnlyRunGetsNoJobs() {
        withDatabase.withPropertyValues("sparta.migrate-only=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(JobScheduler.class);
        });
    }

    @Test
    void aMissingSettingStopsStartUpNamingIt() {
        withDatabase.withPropertyValues("sparta.purge.batch-size=").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("sparta.purge.batch-size"));
    }

    @Test
    void thePodNameIsHostnameAndOtherwiseTheMachinesName() {
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("k8s", Map.of("HOSTNAME", "hello-7f9c-x2k")));
        assertThat(JobsAutoConfiguration.podName(environment)).isEqualTo("hello-7f9c-x2k");

        var noHostname = new StandardEnvironment();
        noHostname.getPropertySources().addFirst(new MapPropertySource("k8s", Map.of("HOSTNAME", " ")));
        assertThat(JobsAutoConfiguration.podName(noHostname)).isNotBlank().isNotEqualTo(" ");
    }
}
