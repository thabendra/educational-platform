package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.platform.jobs.PurgeRunner;
import com.sparta.platform.jobs.testing.PurgeChecks;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

/**
 * Clean up and watch (PLT-04 sub-problem 6) on a real PostgreSQL: the nightly purges through PLT-07's runner
 * (AC-9, and given-up email rows) and the outbox metrics as Prometheus shows them (AC-11).
 */
@Testcontainers
class OutboxCleanupAndMetricsTest {

    private static final Duration SEVEN_DAYS = Duration.ofDays(7);
    private static final PurgeRegistration PUBLISHED = OutboxAutoConfiguration.publishedPurge("account", SEVEN_DAYS);
    private static final PurgeRegistration FAILED_EMAILS =
            OutboxAutoConfiguration.failedEmailsPurge("account", SEVEN_DAYS);

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("outbox").withUsername("outbox").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static NamedParameterJdbcTemplate named;
    static PurgeRunner purges;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/outbox").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        named = new NamedParameterJdbcTemplate(dataSource);
        // The catalogue's purge settings: batches of 1,000, no pause needed here, 60 min max, 60 s statements.
        purges = new PurgeRunner(jdbc, new DataSourceTransactionManager(dataSource), 1_000, Duration.ZERO,
                Duration.ofMinutes(60), Duration.ofSeconds(60));
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE outbox");
    }

    /** {@code n} rows: destination, written {@code age} ago, published / given up that long ago when asked. */
    private static void rows(int n, String destination, Duration age, boolean published, boolean failed) {
        jdbc.update("""
                INSERT INTO outbox (id, destination, type, schema_version, aggregate_id, aggregate_version, payload,
                                    occurred_at, published_at, failed_at)
                SELECT gen_random_uuid(), ?, 'test.ping', 1, gen_random_uuid(), 0, '{"n": 1}',
                       now() - make_interval(secs => ?),
                       CASE WHEN ? THEN now() - make_interval(secs => ?) END,
                       CASE WHEN ? THEN now() - make_interval(secs => ?) END
                FROM generate_series(1, ?)""",
                destination, (double) age.toSeconds(), published, (double) age.toSeconds(), failed,
                (double) age.toSeconds(), n);
    }

    private static long count(String where) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE " + where, Long.class);
    }

    /** Records the batch sizes PLT-07's runner reports. */
    private static final class Batches implements JobContext {
        final List<Long> sizes = new CopyOnWriteArrayList<>();

        @Override
        public String jobName() {
            return "account.purge-outbox";
        }

        @Override
        public boolean shouldStop() {
            return false;
        }

        @Override
        public void reportProgress(long rows) {
            sizes.add(rows);
        }
    }

    // ── Purges ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void publishedRowsOlderThanSevenDaysAreDeletedInBatchesOf1000AndUnpublishedNever() {     // AC-9
        rows(2_500, "topic:sparta-video-events", Duration.ofDays(8), true, false);
        rows(100, "topic:sparta-video-events", Duration.ofDays(1), true, false);
        rows(50, "topic:sparta-video-events", Duration.ofDays(30), false, false);    // never sent: broker down

        var batches = new Batches();
        assertThat(purges.run(PUBLISHED, batches)).isEqualTo(2_500);
        assertThat(batches.sizes).containsExactly(1_000L, 1_000L, 500L);
        assertThat(count("published_at IS NOT NULL")).isEqualTo(100);
        assertThat(count("published_at IS NULL")).as("unpublished rows are never deleted").isEqualTo(50);
    }

    @Test
    void givenUpEmailRowsAreDeletedAfterSevenDaysToo() {                                       // K2
        rows(20, "email:password_changed", Duration.ofDays(8), false, true);
        rows(5, "email:password_changed", Duration.ofDays(1), false, true);
        rows(3, "email:password_changed", Duration.ofDays(30), false, false);       // still waiting: kept

        assertThat(purges.run(FAILED_EMAILS, new Batches())).isEqualTo(20);
        assertThat(count("failed_at IS NOT NULL")).isEqualTo(5);
        assertThat(count("failed_at IS NULL")).isEqualTo(3);
    }

    @Test
    void bothPurgesNameATimeColumnWithItsOwnIndexAndKeepNewerRows() {                         // PLT-07 AC-11
        PurgeChecks.assertIndexed(jdbc, PUBLISHED);
        PurgeChecks.assertIndexed(jdbc, FAILED_EMAILS);
        PurgeChecks.assertNewerRowsStay(jdbc, purges, PUBLISHED,
                age -> rows(1, "topic:sparta-video-events", age, true, false));
        jdbc.execute("TRUNCATE outbox");
        PurgeChecks.assertNewerRowsStay(jdbc, purges, FAILED_EMAILS,
                age -> rows(1, "email:password_changed", age, false, true));
    }

    @Test
    void theJobNamesStartWithTheService() {
        assertThat(PUBLISHED.name()).isEqualTo("account.purge-outbox");
        assertThat(FAILED_EMAILS.name()).isEqualTo("account.purge-failed-emails");
    }

    // ── Metrics ─────────────────────────────────────────────────────────────────────────────────────────

    private static double value(String scrape, String series) {
        Matcher m = Pattern.compile("(?m)^" + Pattern.quote(series) + " (\\S+)$").matcher(scrape);
        assertThat(m.find()).as("series %s in%n%s", series, scrape).isTrue();
        return Double.parseDouble(m.group(1));
    }

    @Test
    void anEventWaitingMoreThan60sShowsInTheAgeGaugeAndWaitingEmailsAreCountedApart() {      // AC-11
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        new OutboxMetrics(prometheus).withGauges(named);
        rows(3, "topic:sparta-video-events", Duration.ofSeconds(90), false, false);
        rows(2, "email:password_changed", Duration.ofHours(2), false, false);       // waits for its hourly try
        rows(4, "topic:sparta-video-events", Duration.ofHours(5), true, false);     // published: not waiting
        rows(1, "email:password_changed", Duration.ofDays(2), false, true);         // given up: not waiting

        String scrape = prometheus.scrape();
        assertThat(value(scrape, "outbox_unpublished_rows{kind=\"event\"}")).isEqualTo(3);
        assertThat(value(scrape, "outbox_oldest_unpublished_age_seconds{kind=\"event\"}")).isBetween(89.0, 100.0);
        assertThat(value(scrape, "outbox_unpublished_rows{kind=\"email\"}")).isEqualTo(2);
        assertThat(value(scrape, "outbox_oldest_unpublished_age_seconds{kind=\"email\"}"))
                .isBetween(7_199.0, 7_210.0);
    }

    @Test
    void withNothingWaitingTheGaugesAreZero() {
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        new OutboxMetrics(prometheus).withGauges(named);
        String scrape = prometheus.scrape();
        assertThat(value(scrape, "outbox_unpublished_rows{kind=\"event\"}")).isZero();
        assertThat(value(scrape, "outbox_oldest_unpublished_age_seconds{kind=\"event\"}")).isZero();
    }

    @Test
    void whileTheDatabaseIsDownTheGaugesHaveNoValue() {
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var down = new NamedParameterJdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://localhost:1/none"));
        new OutboxMetrics(prometheus).withGauges(down);
        assertThat(value(prometheus.scrape(), "outbox_unpublished_rows{kind=\"event\"}")).isNaN();
    }

    @Test
    void theRelayCountsSendsPerDestinationAndGivenUpEmails() {
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var metrics = new OutboxMetrics(prometheus);
        rows(3, "topic:sparta-video-events", Duration.ZERO, false, false);
        rows(2, "topic:sparta-missing-events", Duration.ZERO, false, false);
        rows(1, "email:password_changed", Duration.ofHours(25), false, false);

        var broker = new OutboxRelayTest.FakeBroker() {
            @Override
            Result send(List<OutboxRow> rows) {
                Result result = super.send(rows);
                // SES refuses the email too.
                var refused = new java.util.HashMap<>(result.refused());
                var accepted = new java.util.HashSet<>(result.accepted());
                rows.stream().filter(row -> row.destination().startsWith("email:")).forEach(row -> {
                    accepted.remove(row.id());
                    refused.put(row.id(), "SES 400 MessageRejected");
                });
                return new Result(accepted, refused);
            }
        };
        var store = new OutboxStore(named, new DataSourceTransactionManager(jdbc.getDataSource()));
        new OutboxRelay(store, broker, new OutboxProperties(50, 100, 2000, 30, 1000, 60, 65536, 7,
                List.of(1, 5, 30, 60), 24), metrics).pollOnce();

        String scrape = prometheus.scrape();
        assertThat(value(scrape, "outbox_publish_total{destination=\"topic:sparta-video-events\",result=\"ok\"}"))
                .isEqualTo(3);
        assertThat(value(scrape,
                "outbox_publish_total{destination=\"topic:sparta-missing-events\",result=\"failed\"}")).isEqualTo(2);
        assertThat(value(scrape, "outbox_email_failed_total")).isEqualTo(1);   // written 25 h ago: given up
    }

    @Test
    void eachBrokerCallIsTimed() {
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var metrics = new OutboxMetrics(prometheus);
        metrics.call("topic:sparta-video-events", Duration.ofMillis(40));
        metrics.call("topic:sparta-video-events", Duration.ofMillis(60));
        String scrape = prometheus.scrape();
        assertThat(value(scrape, "outbox_publish_seconds_count{destination=\"topic:sparta-video-events\"}"))
                .isEqualTo(2);
        assertThat(value(scrape, "outbox_publish_seconds_sum{destination=\"topic:sparta-video-events\"}"))
                .isEqualTo(0.1, org.assertj.core.data.Offset.offset(0.001));
    }
}
