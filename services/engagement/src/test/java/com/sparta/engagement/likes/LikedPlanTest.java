package com.sparta.engagement.likes;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.engagement.TestAws;
import com.sparta.engagement.TestSync;
import com.sparta.platform.core.id.Ids;

/**
 * The Liked list's plan (ENG-10, D240 a): among many people's likes, my page is read on likes_user_liked_idx, not by
 * scanning the likes. The search's plan is left to PostgreSQL (the trigram indexes or my likes, whichever is cheaper).
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class LikedPlanTest {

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

    @Test
    void myPageIsReadOnTheLikedIndex() {
        UUID me = Ids.newId();
        sql.update("INSERT INTO video_copy (video_id, vendor_id, status, title, channel_name, version)"
                + " SELECT gen_random_uuid(), gen_random_uuid(), 'AVAILABLE', 'T', 'C', 1 FROM generate_series(1, 5000)");
        sql.update("INSERT INTO likes (user_id, video_id, liked_at) SELECT gen_random_uuid(), video_id,"
                + " now() - random() * interval '30 days' FROM video_copy");
        sql.update("INSERT INTO likes (user_id, video_id) SELECT ?, video_id FROM video_copy LIMIT 30", me);
        sql.execute("ANALYZE likes");
        sql.execute("ANALYZE video_copy");

        List<String> plan = sql.queryForList("EXPLAIN " + LikedVideos.LIST, String.class, me, null, null, null, null,
                null, null, 13);

        assertThat(String.join("\n", plan)).contains("likes_user_liked_idx");
    }
}
