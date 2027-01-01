package com.sparta.engagement;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.copy.ResyncJob;

/**
 * The chart's Flyway Job (SPARTA_MIGRATE_ONLY=true) starts Engagement only to migrate: the platform libraries are off
 * there (no Copies, no ResyncJobs, no listener, no AWS clients), so none of Engagement's own parts that need them may
 * be built either (the lesson of Video's VID-01). The migrations run and the process exits.
 */
@Testcontainers
class MigrateOnlyTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Test
    void theFlywayJobMigratesAndExits_withoutTheCopiesOrFriendsParts() {
        List<String> appBeans = new ArrayList<>();
        SpringApplication app = new SpringApplication(EngagementApplication.class);
        app.addListeners((ApplicationStartedEvent started) -> {   // before the migrate-only runner closes the context
            var built = started.getApplicationContext();
            appBeans.addAll(List.of(built.getBeanNamesForType(ResyncJob.class)));
            for (String name : List.of("accountCopyListener", "videoCopyListener", "copySync",
                    "friendStore", "friendAccept", "friendRequests", "engagementGrpcService", "peopleSearch",
                    "friendAnswers", "friendLists", "friendGrpcService",
                    "subscriptionStore", "subscriptions", "listPaging", "mySubscriptions",
                    "subscriptionLookups", "subscriptionLookupGrpcService",
                    "likeStore", "likes", "likePurge", "likedVideos",
                    "shareStore", "shares")) {
                if (built.containsBean(name)) {
                    appBeans.add(name);
                }
            }
        });

        var context = app.run(
                "--sparta.migrate-only=true",
                "--spring.cloud.aws.region.static=",   // the Job has no AWS settings
                "--spring.cloud.aws.endpoint=",
                "--spring.datasource.url=" + db.getJdbcUrl(),
                "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());

        assertThat(appBeans).isEmpty();
        assertThat(context.isActive()).as("the process exits after the migration").isFalse();
        JdbcTemplate sql = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(),
                db.getPassword()));
        assertThat(sql.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name IN"
                + " ('user_copy', 'video_copy')", Long.class)).isEqualTo(2);
    }
}
