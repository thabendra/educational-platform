package com.sparta.hello;

import java.util.HashMap;
import java.util.Map;

import org.testcontainers.postgresql.PostgreSQLContainer;

/** PostgreSQL for the hello tests, and the settings that point the service at it. */
final class HelloPostgres {

    static final String IMAGE = "postgres:17-alpine";

    private HelloPostgres() {
    }

    static PostgreSQLContainer create() {
        return new PostgreSQLContainer(IMAGE).withDatabaseName("hello").withUsername("hello_app")
                .withPassword("test-only-password");
    }

    /**
     * Command-line style settings for a service started by hand. In tests Flyway runs inside the app
     * (standing in for the migration Job); every port is random.
     */
    static Map<String, Object> settings(PostgreSQLContainer db) {
        Map<String, Object> p = new HashMap<>();
        p.put("spring.datasource.url", db.getJdbcUrl());
        p.put("spring.datasource.username", db.getUsername());
        p.put("SPRING_DATASOURCE_PASSWORD", db.getPassword()); // a secret arrives as an environment variable
        p.put("spring.flyway.enabled", "true");
        p.put("server.port", "0");
        p.put("management.server.port", "0");
        p.put("spring.grpc.server.port", "0");
        return p;
    }

    static String[] args(Map<String, Object> settings) {
        return settings.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
    }
}
