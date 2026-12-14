package com.sparta.hello;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import com.sparta.hellobroken.BrokenPing;
import com.zaxxer.hikari.HikariDataSource;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Start-up rules: settings from environment variables, the mapping check, and a missing database. */
@Testcontainers
class StartupTest {

    @Container
    static PostgreSQLContainer db = HelloPostgres.create();

    @Test
    void environmentVariableChangesThePoolWithNoRebuild() {
        // AC-7: SPARTA_SERVICE_DB_POOL_SIZE=4 in the pod gives a pool of 4.
        try (ConfigurableApplicationContext context = start(Map.of("SPARTA_SERVICE_DB_POOL_SIZE", "4"),
                HelloApplication.class)) {
            assertThat(context.getBean(HikariDataSource.class).getMaximumPoolSize()).isEqualTo(4);
        }
    }

    @Test
    void statementTimeoutIsSetOnEveryConnection() throws Exception {
        try (ConfigurableApplicationContext context = start(Map.of(), HelloApplication.class);
                var connection = context.getBean(HikariDataSource.class).getConnection();
                var result = connection.createStatement().executeQuery("SHOW statement_timeout")) {
            result.next();
            assertThat(result.getString(1)).isEqualTo("5s");
        }
    }

    @Test
    void mappingMismatchStopsStartUpNamingTheColumn() {
        // AC-9: an entity field with no matching column stops start-up.
        assertThatThrownBy(() -> start(Map.of(), HelloApplication.class, BrokenMapping.class).close())
                .hasStackTraceContaining("no_such_column");
    }

    @Test
    void missingDatabaseStopsStartUp() {
        Map<String, Object> settings = HelloPostgres.settings(db);
        settings.put("spring.datasource.url", "jdbc:postgresql://localhost:1/hello");
        settings.put("spring.flyway.enabled", "false");
        var app = new SpringApplication(HelloApplication.class);
        assertThatThrownBy(() -> app.run(HelloPostgres.args(settings)).close()).isNotNull();
    }

    @Test
    void missingSecretStopsStartUpNamingIt() {
        Map<String, Object> settings = HelloPostgres.settings(db);
        settings.remove("SPRING_DATASOURCE_PASSWORD");
        var app = new SpringApplication(HelloApplication.class);
        assertThatThrownBy(() -> app.run(HelloPostgres.args(settings)).close())
                .hasStackTraceContaining("SPRING_DATASOURCE_PASSWORD");
    }

    private ConfigurableApplicationContext start(Map<String, Object> environmentVariables, Class<?>... sources) {
        var env = new StandardEnvironment();
        Map<String, Object> variables = new HashMap<>(System.getenv());
        variables.putAll(environmentVariables);
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        variables));
        var app = new SpringApplication(sources);
        app.setEnvironment(env);
        return app.run(HelloPostgres.args(HelloPostgres.settings(db)));
    }

    @Configuration(proxyBeanMethods = false)
    @EntityScan(basePackageClasses = {HelloPing.class, BrokenPing.class})
    static class BrokenMapping {
    }
}
