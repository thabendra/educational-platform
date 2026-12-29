package com.sparta.account.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.Connection;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.jwt.Role;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.user.UserStatusReader.StatusAndRole;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.error.Unavailability;

/** The refresh's read of a user (ACC-02) on a real PostgreSQL: status and role, within 500 ms. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class UserStatusReaderTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    DataSource dataSource;

    @Autowired
    UserStatusReader reader;

    @BeforeEach
    void empty() {
        sql.update("DELETE FROM users");
    }

    @Test
    void readsTheStatusAndRoleAsTheTableHasThemNow() {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name, password_hash) "
                + "VALUES (?, 'VENDOR', 'ACTIVE', ?, ?, ?)", id, "films@example.test", "Films",
                "$argon2id$v=19$m=19456,t=2,p=1$c2FsdA$aGFzaA");   // a made-up hash: only its form matters
        assertThat(reader.read(id)).contains(new StatusAndRole(UserStatus.ACTIVE, Role.VENDOR));

        sql.update("UPDATE users SET status = 'SUSPENDED', version = version + 1 WHERE id = ?", id);

        assertThat(reader.read(id)).contains(new StatusAndRole(UserStatus.SUSPENDED, Role.VENDOR));
    }

    @Test
    void readsWhenThePasswordLastChangedOrNullForNever() {   // ACC-10's backstop for refresh
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name, password_hash) "
                + "VALUES (?, 'VENDOR', 'ACTIVE', ?, ?, ?)", id, "changed@example.test", "Changed",
                "$argon2id$v=19$m=19456,t=2,p=1$c2FsdA$aGFzaA");
        assertThat(reader.read(id)).hasValueSatisfying(user -> assertThat(user.passwordChangedAt()).isNull());

        java.time.Instant changed = java.time.Instant.parse("2026-12-29T10:00:00.123Z");
        sql.update("UPDATE users SET password_changed_at = ?, version = version + 1 WHERE id = ?",
                java.sql.Timestamp.from(changed), id);

        assertThat(reader.read(id)).contains(new StatusAndRole(UserStatus.ACTIVE, Role.VENDOR, changed));
    }

    @Test
    void noRowIsEmpty() {
        assertThat(reader.read(UUID.randomUUID())).isEmpty();
    }

    @Test
    void aReadSlowerThan500MsIsCancelledAsUnavailableAndTheLimitStaysInItsTransaction() throws Exception {
        try (Connection locker = dataSource.getConnection()) {
            locker.setAutoCommit(false);
            locker.createStatement().execute("LOCK TABLE users IN ACCESS EXCLUSIVE MODE");   // every read waits

            long start = System.nanoTime();
            Throwable failure = catchThrowable(() -> reader.read(UUID.randomUUID()));
            long tookMs = (System.nanoTime() - start) / 1_000_000;

            assertThat(failure).isNotNull();
            assertThat(Unavailability.isUnavailable(failure)).as("answered 503 SERVICE_UNAVAILABLE").isTrue();
            assertThat(tookMs).isBetween(400L, 3_000L);
            locker.rollback();
        }
        for (int i = 0; i < 5; i++) {   // every pooled connection is back on the service's own limit
            assertThat(sql.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("5s");
        }
    }
}
