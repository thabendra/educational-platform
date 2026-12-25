package com.sparta.platform.copy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.sparta.platform.jobs.JobsAutoConfiguration;

/**
 * When the copy library switches itself on (PLT-06). No database connection is opened here: no copy is declared, so
 * the start-up resync has nothing to look at.
 */
class CopyAutoConfigurationTest {

    static final String[] SETTINGS = {
            "spring.application.name=test",
            "sparta.copy.resync-page-size=500", "sparta.copy.resync-pause-ms=50",
            "sparta.copy.resync-weekly-cron=0 0 3 * * SUN", "sparta.copy.lag-alert-sec=60",
            "sparta.jobs.lease-sec=60", "sparta.jobs.renew-every-sec=20", "sparta.jobs.start-jitter-max-sec=300",
            "sparta.purge.batch-size=1000", "sparta.purge.pause-ms=100", "sparta.purge.daily-cron=0 0 2 * * *",
            "sparta.purge.max-run-minutes=60", "sparta.service.job-statement-timeout-ms=60000"};

    static final AutoConfigurations WITH_DATABASE = AutoConfigurations.of(
            org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class,
            org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration.class,
            org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration.class,
            JobsAutoConfiguration.class,
            CopyAutoConfiguration.class);

    private final ApplicationContextRunner withDatabase = new ApplicationContextRunner()
            .withConfiguration(WITH_DATABASE)
            .withPropertyValues(SETTINGS)
            .withPropertyValues("spring.datasource.url=jdbc:postgresql://localhost:1/none");

    @Test
    void aServiceWithADatabaseGetsCopiesAndTheResyncFactory() {
        withDatabase.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(Copies.class).hasSingleBean(ResyncJobs.class);
            assertThat(context.getBean(ResyncJobs.class).jobs()).isEmpty();
        });
    }

    @Test
    void aServiceWithoutADatabaseGetsNothing() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JobsAutoConfiguration.class, CopyAutoConfiguration.class))
                .withPropertyValues(SETTINGS)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(Copies.class).doesNotHaveBean(ResyncJobs.class);
                });
    }

    @Test
    void theMigrateOnlyRunGetsNothing() {
        withDatabase.withPropertyValues("sparta.migrate-only=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ResyncJobs.class);
        });
    }

    @Test
    void aMissingOrWrongSettingStopsStartUpNamingIt() {
        withDatabase.withPropertyValues("sparta.copy.resync-page-size=").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("sparta.copy.resync-page-size"));
        withDatabase.withPropertyValues("sparta.copy.resync-page-size=1001").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("sparta.copy.resync-page-size must be between 1 and 1000: 1001"));
        withDatabase.withPropertyValues("sparta.copy.resync-pause-ms=-1").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("sparta.copy.resync-pause-ms must not be negative"));
        withDatabase.withPropertyValues("sparta.copy.resync-weekly-cron=").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("sparta.copy.resync-weekly-cron"));
    }

    @Test
    void theLeaseNamesNeedTheServicesName() {
        withDatabase.withPropertyValues("spring.application.name=").run(context ->
                assertThat(context).hasFailed().getFailure().hasStackTraceContaining("spring.application.name"));
    }
}
