package com.sparta.platform.core.data;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.Duration;
import java.util.TimeZone;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.sparta.platform.core.data.ExampleApplication.Example;
import com.sparta.platform.core.data.ExampleApplication.ExampleRepository;
import com.sparta.platform.core.id.Ids;

/**
 * PLT-03 AC-12, database side: on a machine in another zone (here Asia/Colombo, UTC+05:30), a stored
 * time is still the same moment in Java and in PostgreSQL. The starter sets the same Hibernate setting
 * in every service; the JSON side is checked in the starter's JsonMappersTest.
 */
@SpringBootTest(classes = ExampleApplication.class,
        properties = "spring.jpa.properties.hibernate.jdbc.time_zone=UTC")
class UtcTimesTest {

    private static TimeZone original;

    @BeforeAll
    static void laptopInColombo() {
        original = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Colombo"));
    }

    @AfterAll
    static void restore() {
        TimeZone.setDefault(original);
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry r) {
        JpaTestSupport.register(r);
    }

    @Autowired
    ExampleRepository repository;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void theStoredMomentIsTheSameInJavaAndInTheDatabase() {
        Example saved = repository.save(new Example(Ids.newId(), "utc"));

        // What PostgreSQL holds, written out by PostgreSQL itself in UTC (no Java time code involved).
        String inDatabase = jdbc.queryForObject(
                "SELECT to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') FROM example WHERE id = ?",
                String.class, saved.getId());

        assertThat(Instant.parse(inDatabase)).isEqualTo(saved.getCreatedAt());
    }

    @Test
    void aLoadedTimeIsTheSameMomentAsTheSavedOne() {
        Example saved = repository.save(new Example(Ids.newId(), "utc"));

        Example loaded = repository.findById(saved.getId()).orElseThrow();

        assertThat(loaded.getCreatedAt()).isEqualTo(saved.getCreatedAt());
        // Not five and a half hours off: the database's own clock (read as seconds, no zone) agrees.
        long dbNow = jdbc.queryForObject("SELECT floor(extract(epoch FROM now()))::bigint", Long.class);
        assertThat(Duration.between(loaded.getCreatedAt(), Instant.ofEpochSecond(dbNow)).abs())
                .isLessThan(Duration.ofMinutes(10));
    }
}
