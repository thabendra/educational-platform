package com.sparta.platform.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.OriginTrackedMapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class SpartaEnvironmentPostProcessorTest {

    private final SpartaEnvironmentPostProcessor processor = new SpartaEnvironmentPostProcessor(destination -> destination.get());

    @Test
    void defaultsComeFromTheCatalogue() {
        var env = environment(Map.of());
        assertThat(env.getProperty("sparta.service.http-port")).isEqualTo("8080");
        assertThat(env.getProperty("sparta.service.grpc-port")).isEqualTo("9090");
        assertThat(env.getProperty("sparta.service.management-port")).isEqualTo("8081");
        assertThat(env.getProperty("sparta.service.max-request-bytes")).isEqualTo("1048576");
        assertThat(env.getProperty("sparta.service.db-pool-size")).isEqualTo("10");
        // a service group gets its own prefix
        assertThat(env.getProperty("sparta.account.secrets.refresh-sec")).isEqualTo("300");
    }

    @Test
    void platformSettingsUseTheCatalogueValues() {
        var env = environment(Map.of());
        assertThat(env.getProperty("server.port")).isEqualTo("8080");
        assertThat(env.getProperty("management.server.port")).isEqualTo("8081");
        assertThat(env.getProperty("spring.grpc.server.port")).isEqualTo("9090");
        assertThat(env.getProperty("spring.grpc.server.servlet.enabled")).isEqualTo("false");
        assertThat(env.getProperty("spring.lifecycle.timeout-per-shutdown-phase")).isEqualTo("20s");
        assertThat(env.getProperty("spring.datasource.hikari.connection-init-sql"))
                .isEqualTo("SET statement_timeout = 5000");
        assertThat(env.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
        assertThat(env.getProperty("spring.jpa.open-in-view")).isEqualTo("false");
        assertThat(env.getProperty("spring.flyway.enabled")).isEqualTo("false");
        assertThat(env.getProperty("spring.flyway.locations")).isEqualTo("classpath:db/common,classpath:db/migration");
        assertThat(env.getProperty("spring.flyway.out-of-order")).isEqualTo("true");          // CON-04: a late V0_6
        assertThat(env.getProperty("spring.threads.virtual.enabled")).isEqualTo("true");
        assertThat(env.getProperty("spring.jpa.properties.hibernate.jdbc.time_zone")).isEqualTo("UTC");
    }

    @Test
    void theJobsEndpointIsExposedOnTheManagementPort() {                                        // PLT-07
        var env = environment(Map.of());
        assertThat(env.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,info,openapi,jobs,resync");
        assertThat(env.getProperty("management.endpoints.web.path-mapping.jobs")).isEqualTo("actuator/jobs");
        assertThat(env.getProperty("management.endpoints.web.path-mapping.resync")).isEqualTo("actuator/resync");   // PLT-06
    }

    @Test
    void flywayReadsTheJobLockMigrationOnlyInServicesWithTheJobsLibrary(@TempDir Path classes) throws Exception {
        Files.createDirectories(classes.resolve("db/jobs"));
        try (var withJobs = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(withJobs).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/jobs,classpath:db/migration");
        }
        try (var without = new URLClassLoader(new URL[0], null)) {
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(without).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/migration");
        }
    }

    @Test
    void flywayReadsTheOutboxMigrationOnlyInServicesWithTheOutboxLibrary(@TempDir Path classes) throws Exception {
        Files.createDirectories(classes.resolve("db/outbox"));
        try (var withOutbox = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {    // PLT-04
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(withOutbox).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/outbox,classpath:db/migration");
        }
        Files.createDirectories(classes.resolve("db/jobs"));
        try (var withBoth = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(withBoth).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/outbox,classpath:db/jobs,classpath:db/migration");
        }
    }

    @Test
    void flywayReadsTheProcessedEventsMigrationOnlyInServicesWithTheListenerLibrary(@TempDir Path classes)
            throws Exception {                                                                  // PLT-05
        Files.createDirectories(classes.resolve("db/listener"));
        try (var withListener = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(withListener).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/listener,classpath:db/migration");
        }
        // A service that sends and listens and has jobs (Video): every shared migration, in version order.
        Files.createDirectories(classes.resolve("db/outbox"));
        Files.createDirectories(classes.resolve("db/jobs"));
        try (var all = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(all).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/outbox,classpath:db/listener,classpath:db/jobs,"
                            + "classpath:db/migration");
        }
    }

    @Test
    void flywayReadsTheCopyTriggerOnlyInServicesWithTheCopyLibrary(@TempDir Path classes) throws Exception {   // PLT-06
        Files.createDirectories(classes.resolve("db/copy"));
        Files.createDirectories(classes.resolve("db/jobs"));
        try (var withCopies = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(withCopies).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/copy,classpath:db/jobs,classpath:db/migration");
        }
        // Engagement: listens, has copies and jobs; Video also sends. Every shared migration, in version order.
        Files.createDirectories(classes.resolve("db/outbox"));
        Files.createDirectories(classes.resolve("db/listener"));
        try (var all = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(all).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/outbox,classpath:db/listener,classpath:db/copy,"
                            + "classpath:db/jobs,classpath:db/migration");
        }
    }

    @Test
    void flywayReadsTheIdempotencyMigrationOnlyInServicesWithTheWebLibrary(@TempDir Path classes) throws Exception {
        Files.createDirectories(classes.resolve("db/web"));                                     // CON-04
        try (var withWeb = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(withWeb).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/web,classpath:db/migration");
        }
        // Every shared migration, in version order (V0_1 to V0_6), then the service's own.
        for (String folder : new String[] {"db/outbox", "db/listener", "db/copy", "db/jobs"}) {
            Files.createDirectories(classes.resolve(folder));
        }
        try (var all = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            assertThat(SpartaEnvironmentPostProcessor.platformDefaults(all).get("spring.flyway.locations"))
                    .isEqualTo("classpath:db/common,classpath:db/outbox,classpath:db/listener,classpath:db/copy,"
                            + "classpath:db/jobs,classpath:db/web,classpath:db/migration");
        }
    }

    @Test
    void theJvmRunsInUtcWhateverZoneItStartedIn() {                                            // PLT-03
        TimeZone before = TimeZone.getDefault();
        String property = System.getProperty("user.timezone");
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Colombo"));

            environment(Map.of());

            assertThat(TimeZone.getDefault().getID()).isEqualTo("UTC");
            assertThat(System.getProperty("user.timezone")).isEqualTo("UTC");
        } finally {
            TimeZone.setDefault(before);
            System.setProperty("user.timezone", property);
        }
    }

    @Test
    void environmentVariablesOverride() {
        // AC-7: SPARTA_SERVICE_DB_POOL_SIZE=4 changes the pool with no rebuild.
        var env = environment(Map.of("SPARTA_SERVICE_DB_POOL_SIZE", "4", "SPARTA_SERVICE_HTTP_PORT", "9999"));
        assertThat(env.getProperty("spring.datasource.hikari.maximum-pool-size")).isEqualTo("4");
        assertThat(env.getProperty("server.port")).isEqualTo("9999");
    }

    @Test
    void migrateOnlyModeTurnsOffServersAndRunsFlyway() {
        var env = environment(Map.of("SPARTA_MIGRATE_ONLY", "true"));
        assertThat(env.getProperty("spring.main.web-application-type")).isEqualTo("none");
        assertThat(env.getProperty("spring.grpc.server.enabled")).isEqualTo("false");
        assertThat(env.getProperty("spring.flyway.enabled")).isEqualTo("true");
        assertThat(env.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("none");
        for (String client : List.of("ses", "sns", "sqs", "s3")) {   // the Job has no AWS settings (ACC-03)
            assertThat(env.getProperty("spring.cloud.aws." + client + ".enabled")).as(client).isEqualTo("false");
        }
    }

    @Test
    void gettingARedisConnectionHasTheConnectTimeout() {   // each command's 200 ms: SpartaDataConfiguration
        var env = environment(Map.of());
        assertThat(env.getProperty("spring.data.redis.timeout")).isEqualTo("2000ms");
        assertThat(env.getProperty("spring.data.redis.connect-timeout")).isEqualTo("2000ms");
    }

    @Test
    void outsideMigrateOnlyModeTheAwsClientsAreLeftAlone() {
        var env = environment(Map.of());
        assertThat(env.getProperty("spring.cloud.aws.ses.enabled")).isNull();
    }

    @Test
    void missingSecretStopsStartUpNamingIt() {
        var env = new StandardEnvironment();
        env.getPropertySources().addLast(new OriginTrackedMapPropertySource("Config resource 'application.yml'",
                Map.of("spring.datasource.password", "${SPRING_DATASOURCE_PASSWORD}",
                        "spring.datasource.url", "${SPRING_DATASOURCE_URL:jdbc:postgresql://localhost/x}")));
        assertThatThrownBy(() -> processor.postProcessEnvironment(env, new SpringApplication()))
                .hasMessageContaining("SPRING_DATASOURCE_PASSWORD (for spring.datasource.password)")
                .hasMessageNotContaining("SPRING_DATASOURCE_URL");
    }

    @Test
    void presentSecretPasses() {
        var env = new StandardEnvironment();
        env.getPropertySources().addLast(new OriginTrackedMapPropertySource("Config resource 'application.yml'",
                Map.of("spring.datasource.password", "${SPRING_DATASOURCE_PASSWORD}")));
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("env",
                Map.of("SPRING_DATASOURCE_PASSWORD", "s3cret")));
        processor.postProcessEnvironment(env, new SpringApplication());
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("s3cret");
    }

    @Test
    void listDefaultsBecomeIndexedProperties() {
        Map<String, Object> flat = SpartaEnvironmentPostProcessor.catalogueDefaults(Map.of("settings",
                Map.of("shared", Map.of("x.list", Map.of("default", List.of("a", "b"))))));
        assertThat(flat).containsEntry("sparta.x.list[0]", "a").containsEntry("sparta.x.list[1]", "b");
    }

    private StandardEnvironment environment(Map<String, Object> variables) {
        var env = new StandardEnvironment();
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        variables));
        processor.postProcessEnvironment(env, new SpringApplication());
        return env;
    }
}
