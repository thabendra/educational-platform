package com.sparta.platform.core.data;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One PostgreSQL for the JPA tests of this package; settings like a service's. */
final class JpaTestSupport {

    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("example").withUsername("example_migrator").withPassword("test-only-password");

    static {
        DB.start();
    }

    private JpaTestSupport() {
    }

    static void register(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", DB::getJdbcUrl);
        r.add("spring.datasource.username", DB::getUsername);
        r.add("spring.datasource.password", DB::getPassword);
        r.add("spring.flyway.locations", () -> "classpath:db/common,classpath:db/migration");
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        r.add("spring.jpa.open-in-view", () -> "false");
        r.add("spring.jpa.properties.hibernate.session_factory.statement_inspector", SqlLog.class::getName);
    }
}
