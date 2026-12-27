package com.sparta.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.sparta.account.jwt.JwksController;
import com.sparta.account.jwt.KeySetLoader;
import com.sparta.account.jwt.TokenIssuer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The chart's Flyway Job (SPARTA_MIGRATE_ONLY=true) starts Account without the signing key set: it is mounted into
 * Account's pods only. The migration runs and the process exits, with none of the JWT parts (ACC-01; found on kind,
 * where the Job failed with "the signing key set ... can't be read").
 */
@Testcontainers
class MigrateOnlyTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @TempDir
    Path dir;

    @Test
    void theFlywayJobRunsWithoutTheSigningKeys() {
        List<Class<?>> jwtBeans = new ArrayList<>();
        SpringApplication app = new SpringApplication(AccountApplication.class);
        app.addListeners((ApplicationStartedEvent started) -> {   // before the migrate-only runner closes the context
            for (Class<?> type : List.of(KeySetLoader.class, TokenIssuer.class, JwksController.class)) {
                if (started.getApplicationContext().getBeanNamesForType(type).length > 0) {
                    jwtBeans.add(type);
                }
            }
        });

        var context = app.run(
                "--sparta.migrate-only=true",
                "--sparta.account.jwt.key-set-file=" + dir.resolve("no-such-keys.json"),
                "--spring.datasource.url=" + db.getJdbcUrl(),
                "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());

        assertThat(jwtBeans).isEmpty();
        assertThat(context.isActive()).as("the process exits after the migration").isFalse();
    }
}
