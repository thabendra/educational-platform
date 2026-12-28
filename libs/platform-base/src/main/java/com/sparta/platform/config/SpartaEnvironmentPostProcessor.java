package com.sparta.platform.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.OriginTrackedMapPropertySource;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.ClassUtils;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Gives every SPARTA service the same settings without writing them in each application.yml (PLT-01).
 *
 * <ul>
 *   <li>Defaults for every {@code sparta.*} setting, read from contracts/config/config-catalogue.yaml
 *       (shared.&lt;key&gt; becomes sparta.&lt;key&gt;, &lt;service&gt;.&lt;key&gt; becomes
 *       sparta.&lt;service&gt;.&lt;key&gt;).</li>
 *   <li>The platform rules: ports, graceful shutdown, health probes, JPA rules, pool and timeouts,
 *       JSON logs.</li>
 * </ul>
 *
 * It also makes UTC the JVM's time zone (PLT-03), also when the service was started without
 * -Duser.timezone=UTC (for example from an IDE).
 *
 * The settings are added with the lowest precedence, so application.yml and environment variables
 * override them. In migrate-only mode ({@code SPARTA_MIGRATE_ONLY=true}, used by the Flyway Job of the
 * Helm chart) a few settings are forced so the process only runs the migrations and exits.
 */
public class SpartaEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String CATALOGUE = "sparta/contracts/config-catalogue.yaml";
    static final String CATALOGUE_SOURCE = "spartaConfigCatalogue";
    static final String PLATFORM_SOURCE = "spartaPlatformDefaults";
    static final String MIGRATE_SOURCE = "spartaMigrateOnly";
    public static final String MIGRATE_ONLY = "sparta.migrate-only";

    /** The Spring Cloud AWS clients the services use; none is built in migrate-only mode. */
    static final List<String> AWS_CLIENTS = List.of("ses", "sns", "sqs", "s3");
    /** The job_lock migration of libs/platform-jobs (PLT-07); present only in services with that library. */
    static final String JOBS_MIGRATIONS = "db/jobs";
    /** The outbox migration of libs/platform-outbox (PLT-04); present only in services that send events. */
    static final String OUTBOX_MIGRATIONS = "db/outbox";
    /** The processed_events migration of libs/platform-listener (PLT-05); present only in services that listen. */
    static final String LISTENER_MIGRATIONS = "db/listener";
    /** The copy trigger function of libs/platform-copy (PLT-06); present only in services with copy tables. */
    static final String COPY_MIGRATIONS = "db/copy";
    /** The idempotency_record migration of libs/platform-web (CON-04); present in services with that library. */
    static final String WEB_MIGRATIONS = "db/web";

    private final Log log;

    public SpartaEnvironmentPostProcessor(DeferredLogFactory logs) {
        this.log = logs.getLog(SpartaEnvironmentPostProcessor.class);
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        useUtc();
        var sources = environment.getPropertySources();
        if (!sources.contains(PLATFORM_SOURCE)) {
            sources.addLast(new MapPropertySource(PLATFORM_SOURCE, platformDefaults()));
        }
        if (!sources.contains(CATALOGUE_SOURCE)) {
            sources.addLast(new MapPropertySource(CATALOGUE_SOURCE, catalogueDefaults(load(CATALOGUE))));
        }
        if (environment.getProperty(MIGRATE_ONLY, Boolean.class, false) && !sources.contains(MIGRATE_SOURCE)) {
            sources.addFirst(new MapPropertySource(MIGRATE_SOURCE, migrateOnly()));
        }
        checkRequiredVariables(environment);
    }

    /**
     * All times are UTC (PLT-03): Java's default zone decides how the JDBC driver and any code that
     * forgets a zone read and write times. This runs before the database pool, Hibernate and Jackson
     * start. The image and bootRun already pass -Duser.timezone=UTC; this covers every other way.
     */
    void useUtc() {
        String before = TimeZone.getDefault().getID();
        if (!"UTC".equals(before)) {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            System.setProperty("user.timezone", "UTC");
            log.warn("jvm.timezone_changed: the JVM started in " + before + "; SPARTA runs in UTC");
        }
    }

    /** ${NAME} with no default, NAME in capitals: a value that only an environment variable may give. */
    private static final Pattern REQUIRED_VARIABLE = Pattern.compile("\\$\\{([A-Z][A-Z0-9_]*)}");

    /**
     * Stops start-up when application.yml needs an environment variable (a secret, NFR-SE-09) that is
     * not set. Spring would otherwise keep the text "${NAME}" as the value and fail much later with an
     * unclear error (for example a refused database password).
     */
    static void checkRequiredVariables(ConfigurableEnvironment environment) {
        Set<String> missing = new TreeSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof OriginTrackedMapPropertySource config)) {
                continue; // only the application's own config files
            }
            for (String name : config.getPropertyNames()) {
                if (config.getProperty(name) instanceof CharSequence value) {
                    Matcher m = REQUIRED_VARIABLE.matcher(value);
                    while (m.find()) {
                        if (!environment.containsProperty(m.group(1))) {
                            missing.add(m.group(1) + " (for " + name + ")");
                        }
                    }
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("Missing required setting(s): " + String.join(", ", missing)
                    + ". Set them as environment variables; secrets come from the Kubernetes Secret.");
        }
    }

    /** Turns the catalogue's settings tree into flat sparta.* defaults. */
    static Map<String, Object> catalogueDefaults(Map<String, Object> catalogue) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (!(catalogue.get("settings") instanceof Map<?, ?> groups)) {
            throw new IllegalStateException(CATALOGUE + " has no 'settings' section");
        }
        groups.forEach((group, entries) -> {
            String prefix = "shared".equals(group) ? "sparta." : "sparta." + group + ".";
            if (entries instanceof Map<?, ?> settings) {
                settings.forEach((key, setting) -> {
                    if (setting instanceof Map<?, ?> s && s.get("default") != null) {
                        put(result, prefix + key, s.get("default"));
                    }
                });
            }
        });
        return result;
    }

    private static void put(Map<String, Object> result, String key, Object value) {
        if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                put(result, key + "[" + i + "]", list.get(i));
            }
        } else {
            result.put(key, String.valueOf(value));
        }
    }

    private static boolean has(ClassLoader classLoader, String folder) {
        return classLoader != null && classLoader.getResource(folder) != null;
    }

    /**
     * The Flyway locations of a service, in order: the shared SQL of platform-core, then the migrations of the optional
     * platform libraries the service has, then its own. Public for the migration upgrade test (PLT-09).
     */
    public static List<String> flywayLocations(ClassLoader classLoader) {
        List<String> locations = new ArrayList<>();
        locations.add("classpath:db/common");
        for (String folder : List.of(OUTBOX_MIGRATIONS, LISTENER_MIGRATIONS, COPY_MIGRATIONS, JOBS_MIGRATIONS,
                WEB_MIGRATIONS)) {
            if (has(classLoader, folder)) {
                locations.add("classpath:" + folder);
            }
        }
        locations.add("classpath:db/migration");
        return locations;
    }

    static Map<String, Object> platformDefaults() {
        return platformDefaults(ClassUtils.getDefaultClassLoader());
    }

    /**
     * {@code classLoader} tells which optional platform libraries (platform-outbox, platform-listener, platform-copy,
     * platform-jobs, platform-web) the service has.
     */
    static Map<String, Object> platformDefaults(ClassLoader classLoader) {
        Map<String, Object> p = new LinkedHashMap<>();
        // Ports and shutdown (shared.service.*)
        p.put("server.port", "${sparta.service.http-port}");
        p.put("management.server.port", "${sparta.service.management-port}");
        p.put("spring.grpc.server.port", "${sparta.service.grpc-port}");
        // gRPC gets its own Netty server on the gRPC port; in a servlet app Spring gRPC would otherwise
        // expect to share the HTTP port and start no gRPC server at all.
        p.put("spring.grpc.server.servlet.enabled", "false");
        p.put("server.shutdown", "graceful");
        p.put("spring.lifecycle.timeout-per-shutdown-phase", "${sparta.service.shutdown-grace-sec}s");
        p.put("spring.grpc.server.shutdown-grace-period", "${sparta.service.shutdown-grace-sec}s");

        // Spring MVC on virtual threads (A-28); the gateway is reactive and has no DispatcherServlet.
        if (ClassUtils.isPresent("org.springframework.web.servlet.DispatcherServlet", null)) {
            p.put("spring.threads.virtual.enabled", "true");
        }

        // Management port: only health, info, api-docs, jobs and resync, at the paths the probes, PLT-09, PLT-07
        // and PLT-06 use. The jobs and resync endpoints exist only in services with platform-jobs and platform-copy;
        // elsewhere the names are ignored.
        p.put("management.endpoints.web.base-path", "/");
        p.put("management.endpoints.web.discovery.enabled", "false");
        p.put("management.endpoints.web.exposure.include", "health,info,openapi,jobs,resync");
        p.put("management.endpoints.web.path-mapping.health", "actuator/health");
        p.put("management.endpoints.web.path-mapping.info", "actuator/info");
        p.put("management.endpoints.web.path-mapping.openapi", "v3/api-docs");
        p.put("management.endpoints.web.path-mapping.jobs", "actuator/jobs");
        p.put("management.endpoints.web.path-mapping.resync", "actuator/resync");
        p.put("management.endpoint.health.probes.enabled", "true");
        p.put("management.endpoint.health.show-details", "never");
        p.put("management.endpoint.health.show-components", "never");
        p.put("springdoc.use-management-port", "true");
        // Every service serves grpc.health.v1, even before it has gRPC methods of its own; Spring gRPC
        // adds it by default only when another gRPC service exists. It follows readiness only
        // (GrpcHealthBridge), never the database.
        p.put("spring.grpc.server.health.enabled", "true");
        p.put("spring.grpc.server.health.actuator.enabled", "false");

        // Errors always in the Error schema (SpartaErrorController, SpartaExceptionHandler).
        p.put("spring.mvc.problemdetails.enabled", "false");
        p.put("spring.web.resources.add-mappings", "false");
        p.put("server.error.whitelabel.enabled", "false");
        p.put("server.error.include-stacktrace", "never");
        p.put("server.error.include-message", "never");

        // JSON: unknown fields are ignored by default (lenientMapper); REST bodies use restRequestMapper.
        p.put("spring.jackson.time-zone", "UTC");
        p.put("spring.jackson.deserialization.fail-on-unknown-properties", "false");

        // JPA only maps (A-29); Flyway runs in its own Job, never in the app (§8.14).
        p.put("spring.jpa.hibernate.ddl-auto", "validate");
        p.put("spring.jpa.open-in-view", "false");
        p.put("spring.jpa.properties.hibernate.default_batch_fetch_size", "50");
        // Times in UTC between Java and PostgreSQL, whatever the machine's zone (PLT-03).
        p.put("spring.jpa.properties.hibernate.jdbc.time_zone", "UTC");
        p.put("spring.flyway.enabled", "false");
        // The shared SQL of platform-core (PLT-03: V0_1 ...) first, then platform-outbox's outbox (PLT-04: V0_2),
        // platform-listener's processed_events (PLT-05: V0_3), platform-copy's trigger function (PLT-06: V0_4) and
        // platform-jobs' job_lock (PLT-07: V0_5) and platform-web's idempotency_record (CON-04: V0_6) in services
        // that have them, then the service's own migrations.
        p.put("spring.flyway.locations", String.join(",", flywayLocations(classLoader)));
        // A library migration added after a service already ran its own V1, V2 ... (V0_6 in hello) sorts before
        // them and must still run. Only library migrations (V0_x) may: the upgrade check of every PR (PLT-09,
        // MigrationUpgrade) fails when a service's own migration would run out of order.
        p.put("spring.flyway.out-of-order", "true");

        // Pool and timeouts
        p.put("spring.datasource.hikari.maximum-pool-size", "${sparta.service.db-pool-size}");
        p.put("spring.datasource.hikari.connection-timeout", "${sparta.service.db-connect-timeout-ms}");
        p.put("spring.datasource.hikari.connection-init-sql",
                "SET statement_timeout = ${sparta.service.db-statement-timeout-ms}");
        // Lettuce gives the whole "get a connection" step spring.data.redis.timeout, and on a cold JVM Netty alone
        // takes about a second there (ACC-03 on kind: the first call after start-up got 503). So that one is the
        // connect timeout; each command keeps redis-command-timeout-ms through Lettuce's TimeoutOptions
        // (SpartaDataConfiguration in platform-starter).
        p.put("spring.data.redis.timeout", "${sparta.service.redis-connect-timeout-ms}ms");
        p.put("spring.data.redis.connect-timeout", "${sparta.service.redis-connect-timeout-ms}ms");

        // One JSON object per line on stdout (PLT-01 observability; masking comes with PLT-08).
        p.put("spring.main.banner-mode", "off");
        p.put("logging.structured.format.console", "com.sparta.platform.logging.SpartaJsonLogFormatter");
        return p;
    }

    /**
     * Settings forced in the Flyway Job: no web or gRPC server, no AWS client, Flyway on, no mapping check. The Job
     * gets only the database settings (the chart's migration Job), so a client that needs an AWS region or endpoint
     * would stop it after the migration (ACC-03, found on kind: "Unable to load region").
     */
    static Map<String, Object> migrateOnly() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("spring.main.web-application-type", "none");
        p.put("spring.grpc.server.enabled", "false");
        for (String client : AWS_CLIENTS) {
            p.put("spring.cloud.aws." + client + ".enabled", "false");
        }
        p.put("spring.flyway.enabled", "true");
        p.put("spring.jpa.hibernate.ddl-auto", "none");
        p.put("spring.datasource.hikari.connection-init-sql", "SET statement_timeout = 0");
        return p;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> load(String location) {
        var resource = new ClassPathResource(location);
        try (InputStream in = resource.getInputStream()) {
            Object yaml = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
            return (Map<String, Object>) yaml;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + location + " from the platform starter", e);
        }
    }
}
