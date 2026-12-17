package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PLT-07 performance test and AC-5: a purge of 100,000 rows with the default settings (batches of 1,000,
 * 100 ms pause) while 50 writes a second go on in the same table, half of them updates of rows the purge
 * is deleting. No write may wait more than 1 s, and the purge must reach 20,000 rows a minute (§8.12).
 */
@Testcontainers
class PurgePerformanceTest {

    private static final int OLD_ROWS = 100_000;
    private static final long WRITE_EVERY_MS = 20;              // 50 writes a second

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("purge").withUsername("purge").withPassword("test-only-password");

    @Test
    void purges100000RowsWhileWritesGoOnWithoutWaitingLong() throws Exception {
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE purge_test (
                    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
                    created_at timestamptz NOT NULL,
                    note       text);
                CREATE INDEX purge_test_created_at_idx ON purge_test (created_at);
                """);
        jdbc.update("INSERT INTO purge_test (created_at) "
                + "SELECT now() - interval '91 days' - g * interval '1 second' FROM generate_series(1, ?) g", OLD_ROWS);
        jdbc.execute("ANALYZE purge_test");
        List<UUID> oldIds = jdbc.queryForList("SELECT id FROM purge_test", UUID.class);

        AtomicBoolean purging = new AtomicBoolean(true);
        AtomicLong slowestWriteNanos = new AtomicLong();
        AtomicInteger writes = new AtomicInteger();
        Thread writer = Thread.ofPlatform().name("writer").start(() -> {
            try (Connection c = DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
                 PreparedStatement insert = c.prepareStatement("INSERT INTO purge_test (created_at) VALUES (now())");
                 PreparedStatement update = c.prepareStatement("UPDATE purge_test SET note = 'edited' WHERE id = ?")) {
                while (purging.get()) {
                    long start = System.nanoTime();
                    if (writes.incrementAndGet() % 2 == 0) {
                        insert.executeUpdate();
                    } else {
                        update.setObject(1, oldIds.get(ThreadLocalRandom.current().nextInt(oldIds.size())));
                        update.executeUpdate();
                    }
                    slowestWriteNanos.accumulateAndGet(System.nanoTime() - start, Math::max);
                    Thread.sleep(WRITE_EVERY_MS);
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        PurgeRunner runner = new PurgeRunner(jdbc, new DataSourceTransactionManager(dataSource), 1_000,
                Duration.ofMillis(100), Duration.ofMinutes(60), Duration.ofSeconds(60));
        PurgeRegistration purge = PurgeJob.register("test.purge-test", "purge_test", "created_at",
                Duration.ofDays(90), "");
        long start = System.nanoTime();
        long deleted = runner.run(purge, new JobContext() {
            @Override
            public String jobName() {
                return purge.name();
            }

            @Override
            public boolean shouldStop() {
                return false;
            }

            @Override
            public void reportProgress(long rows) {
                // counted through the return value
            }
        });
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        purging.set(false);
        writer.join();

        double rowsPerMinute = deleted * 60_000.0 / Math.max(1, took.toMillis());
        assertThat(deleted).isEqualTo(OLD_ROWS);
        assertThat(rowsPerMinute).as("rows per minute (took %s)", took).isGreaterThanOrEqualTo(20_000);
        assertThat(writes.get()).as("writes during the purge").isGreaterThan(100);
        assertThat(Duration.ofNanos(slowestWriteNanos.get())).as("slowest write").isLessThan(Duration.ofSeconds(1));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM purge_test WHERE created_at < now() - interval '90 days'",
                Long.class)).isZero();
    }
}
