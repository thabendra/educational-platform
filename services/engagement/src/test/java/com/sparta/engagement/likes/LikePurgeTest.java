package com.sparta.engagement.likes;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.engagement.TestAws;
import com.sparta.engagement.TestSync;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.PurgeRunner;
import com.sparta.platform.jobs.SpartaJob;
import com.sparta.platform.jobs.testing.PurgeChecks;

/**
 * The hourly purge of unliked rows (ENG-09 AC-7, D237 a) on real PostgreSQL: rows unliked longer ago than the Undo
 * window go, in batches; current likes and recent unlikes stay; the cron runs every interval minutes.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
        "sparta.purge.batch-size=100",   // several batches from a few hundred rows
})
@Testcontainers
@Import(TestSync.class)
class LikePurgeTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    LikePurge purge;

    @Autowired
    PurgeRunner runner;

    @Autowired
    LikeSettings settings;

    @Autowired
    Environment environment;

    @BeforeEach
    void clean() {
        sql.update("DELETE FROM likes");
    }

    @Test
    void ac7_unlikedRowsPastTheUndoWindowGoAndTheRestStay() {
        UUID me = Ids.newId();
        UUID current = like(me, null);
        UUID justUnliked = like(me, "5 seconds");
        UUID past = like(me, "11 seconds");
        sql.update("INSERT INTO likes (user_id, video_id, liked_at, unliked_at) SELECT ?, gen_random_uuid(),"
                + " now() - interval '9 days', now() - interval '2 days' FROM generate_series(1, 350)", me);
        sql.update("UPDATE likes SET liked_at = now() - interval '30 days' WHERE video_id = ?", current);
        List<Long> batches = new ArrayList<>();

        purge.run(context(batches));

        assertThat(sql.queryForList("SELECT video_id FROM likes", UUID.class))
                .containsExactlyInAnyOrder(current, justUnliked);
        assertThat(past).isNotNull();
        assertThat(batches.stream().mapToLong(Long::longValue).sum()).isEqualTo(351);
        assertThat(batches).hasSizeGreaterThanOrEqualTo(4).allMatch(rows -> rows <= 100);   // batches of 100
    }

    @Test
    void theRegistrationIsIndexedAndKeepsNewerRows() {
        var registration = LikePurge.registration(settings);
        assertThat(registration.retention()).isEqualTo(Duration.ofSeconds(10));

        PurgeChecks.assertIndexed(sql, registration);
        PurgeChecks.assertNewerRowsStay(sql, runner, registration, age -> sql.update(
                "INSERT INTO likes (user_id, video_id, liked_at, unliked_at)"
                        + " VALUES (?, ?, now() - interval '1 day', now() - make_interval(secs => ?))",
                Ids.newId(), Ids.newId(), (double) age.toSeconds()));
    }

    @Test
    void theJobRunsEveryIntervalMinutes() throws NoSuchMethodException {
        SpartaJob job = LikePurge.class.getMethod("run", JobContext.class).getAnnotation(SpartaJob.class);
        assertThat(job.name()).isEqualTo("engagement.purge-unliked");

        CronExpression hourly = CronExpression.parse(environment.resolveRequiredPlaceholders(job.cron()));
        LocalDateTime start = LocalDateTime.of(2027, 1, 1, 10, 7, 30);
        LocalDateTime first = hourly.next(start);
        assertThat(first).isEqualTo(LocalDateTime.of(2027, 1, 1, 11, 0));   // 60: minute 0 only
        assertThat(hourly.next(first)).isEqualTo(LocalDateTime.of(2027, 1, 1, 12, 0));

        CronExpression quarter = CronExpression.parse(job.cron().replace(
                "${sparta.engagement.likes.unliked-purge-interval-min}", "15"));
        assertThat(quarter.next(start)).isEqualTo(LocalDateTime.of(2027, 1, 1, 10, 15));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    /** A like of a new video; {@code unlikedAgo} null for a current one. */
    UUID like(UUID me, String unlikedAgo) {
        UUID video = Ids.newId();
        sql.update("INSERT INTO likes (user_id, video_id, unliked_at) VALUES (?, ?, now() - ?::interval)", me, video,
                unlikedAgo);
        return video;
    }

    /** A context that keeps each batch's deleted rows. */
    static JobContext context(List<Long> batches) {
        return new JobContext() {
            @Override
            public String jobName() {
                return LikePurge.NAME;
            }

            @Override
            public boolean shouldStop() {
                return false;
            }

            @Override
            public void reportProgress(long deleted) {
                batches.add(deleted);
            }
        };
    }
}
