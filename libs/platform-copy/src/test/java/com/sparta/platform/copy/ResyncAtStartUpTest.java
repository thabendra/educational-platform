package com.sparta.platform.copy;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.jobs.JobScheduler;

/**
 * The library as a service gets it (PLT-06 AC-7 through Spring, start-up, shutdown, the weekly schedule and the
 * performance target): the jobs and copy auto-configurations on a real PostgreSQL, with the owner as the in-process
 * gRPC stub. The service declares its copy's resync job as a bean, as ENG-01 will.
 */
@Testcontainers
class ResyncAtStartUpTest {

    static final CopyTable TEST_COPY = CopyTable.builder("test_copy").key("id")
            .group("name", "name_version", "name", "status")
            .group("score", "score_version", "score")
            .statusColumn("status")
            .build();

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("startup").withUsername("startup_migrator").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static AccountSyncStub owner;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/copy", "classpath:db/jobs", "classpath:db/test-copy").load().migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
    }

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM test_copy");
        jdbc.update("DELETE FROM job_lock");
        owner = new AccountSyncStub();
    }

    @AfterEach
    void close() {
        owner.close();
    }

    /** The service: its copy's resync job, made by the library's factory. */
    @Configuration(proxyBeanMethods = false)
    static class Service {
        @Bean
        ResyncJob testCopyResync(ResyncJobs resyncs) {
            return resyncs.create(TEST_COPY, owner.source());
        }
    }

    /** Two jobs for one table: a mistake that must stop start-up. */
    @Configuration(proxyBeanMethods = false)
    static class TwoJobsForOneTable {
        @Bean
        ResyncJob first(ResyncJobs resyncs) {
            return resyncs.create(TEST_COPY, owner.source());
        }

        @Bean
        ResyncJob second(ResyncJobs resyncs) {
            return resyncs.create(TEST_COPY, owner.source());
        }
    }

    private ApplicationContextRunner service(String... settings) {
        return new ApplicationContextRunner()
                .withConfiguration(CopyAutoConfigurationTest.WITH_DATABASE)
                .withPropertyValues(CopyAutoConfigurationTest.SETTINGS)
                .withPropertyValues("spring.datasource.url=" + DB.getJdbcUrl(),
                        "spring.datasource.username=" + DB.getUsername(),
                        "spring.datasource.password=" + DB.getPassword())
                .withPropertyValues(settings)
                .withUserConfiguration(Service.class);
    }

    @Test
    void anEmptyCopyIsFilledWhenTheServiceStarts() {   // AC-7
        owner.users(1234);

        service().run(context -> {
            assertThat(context).hasNotFailed();
            waitFor(() -> rows() == 1234 && context.getBean(ResyncJobs.class).runningNow() == 0, Duration.ofSeconds(30));
            assertThat(owner.calls).hasValue(3);   // 500, 500, 234
            assertThat(owner.pageSizes).containsOnly(500);
            assertThat(jdbc.queryForObject("SELECT last_success_at IS NOT NULL FROM job_lock"
                    + " WHERE name = 'test.resync-test-copy'", Boolean.class)).isTrue();
        });
    }

    @Test
    void aCopyWithRowsIsNotResyncedAtStartUp() {
        owner.users(3);
        jdbc.update("INSERT INTO test_copy (id, name, status, name_version) VALUES (?, 'x', 'ACTIVE', 1)",
                UUID.randomUUID());

        service().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ResyncJobs.class).runningNow()).isZero();
            assertThat(owner.calls).hasValue(0);
        });
    }

    @Test
    void theSchedulerRunsTheResyncWeeklyUnderItsLeaseName() {
        service().run(context -> {
            assertThat(context.getBean(JobScheduler.class).crons())
                    .containsEntry("test.resync-test-copy", "0 0 3 * * SUN");
            assertThat(context.getBean(ResyncJobs.class).jobs()).extracting(ResyncJob::name)
                    .containsExactly("test.resync-test-copy");
        });
    }

    @Test
    void theWeeklyCronComesFromTheSettings() {
        service("sparta.copy.resync-weekly-cron=0 30 4 * * SAT").run(context ->
                assertThat(context.getBean(JobScheduler.class).crons())
                        .containsEntry("test.resync-test-copy", "0 30 4 * * SAT"));
    }

    @Test
    void twoResyncJobsForOneTableStopStartUp() {
        service().withUserConfiguration(TwoJobsForOneTable.class).run(context ->
                assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("two resync jobs for the copy table test_copy"));
    }

    @Test
    void shutdownStopsTheStartUpResyncAfterItsPageAndReleasesTheLease() {
        owner.users(5000);

        service("sparta.copy.resync-pause-ms=300").run(context -> {
            waitFor(() -> rows() >= 500, Duration.ofSeconds(30));   // page 1 applied, now pausing

            context.close();   // SIGTERM: Spring waits for the run

            assertThat(rows()).isLessThan(5000).isEqualTo(owner.calls.get() * 500);   // whole pages only
            assertThat(jdbc.queryForMap("SELECT locked_until <= now() AS released, last_error FROM job_lock"
                    + " WHERE name = 'test.resync-test-copy'"))
                    .containsEntry("released", true)
                    .hasEntrySatisfying("last_error", e -> assertThat((String) e).contains("stopped after page"));
        });
    }

    @Test
    void aFullResyncOf10000RowsWithTheDefaultSettingsTakesAtMost2Minutes() {   // performance
        owner.users(10_000);
        long start = System.nanoTime();

        service().run(context ->   // the catalogue's defaults: 500 rows per page, 50 ms between pages
                waitFor(() -> rows() == 10_000 && context.getBean(ResyncJobs.class).runningNow() == 0,
                        Duration.ofMinutes(2)));

        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(took).isLessThanOrEqualTo(Duration.ofMinutes(2));
        assertThat(owner.calls).hasValue(21);   // 20 full pages, then an empty last one
        System.out.println("resync of 10,000 rows took " + took.toMillis() + " ms");
    }

    private static int rows() {
        return jdbc.queryForObject("SELECT count(*) FROM test_copy", Integer.class);
    }

    private static void waitFor(BooleanSupplier condition, Duration max) {
        long end = System.nanoTime() + max.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("condition not met within " + max);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
