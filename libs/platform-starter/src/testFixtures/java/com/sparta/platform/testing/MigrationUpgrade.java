package com.sparta.platform.testing;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Assumptions;

import com.sparta.platform.config.SpartaEnvironmentPostProcessor;

/**
 * The migration upgrade check of PLT-09 (database.migration_checks): on an empty PostgreSQL, first the migrations of
 * main, then the ones of this branch, as a real deploy does. A fresh install alone cannot see a migration that comes
 * too late (for example a new V0_5 when V1 is already applied) or a changed migration that main already ran.
 *
 * <p>The build extracts main's db folders into the folder named by the system property {@code sparta.upgrade.main-dir}
 * (sparta.java-service, task extractMainMigrations). Without it the check is skipped, with the reason.
 */
public final class MigrationUpgrade {

    public static final String MAIN_DIR = "sparta.upgrade.main-dir";

    private MigrationUpgrade() {
    }

    public static void check(String jdbcUrl, String user, String password) {
        String property = System.getProperty(MAIN_DIR);
        Path mainDir = property == null ? null : Path.of(property);
        Assumptions.assumeTrue(mainDir != null && Files.isDirectory(mainDir),
                "No migrations of main to upgrade from (" + MAIN_DIR + " = " + property + "): run with Gradle and a "
                        + "fetched origin/main");

        List<String> branch = SpartaEnvironmentPostProcessor.flywayLocations(MigrationUpgrade.class.getClassLoader());
        List<String> main = onMain(mainDir, branch);

        if (!main.isEmpty()) {
            MigrateResult before = flyway(jdbcUrl, user, password, main).migrate();
            assertThat(before.success).as("main's migrations on an empty database").isTrue();
        }
        Flyway after = flyway(jdbcUrl, user, password, branch);
        after.validateWithResult();   // a checksum change of an applied migration shows up below as a failure
        MigrateResult result = after.migrate();
        assertThat(result.success).as("this branch's migrations on top of main's").isTrue();
    }

    /** For each classpath:db/<x> of the branch, main's folder(s) with that name, as filesystem locations. */
    private static List<String> onMain(Path mainDir, List<String> branchLocations) {
        List<String> result = new ArrayList<>();
        for (String location : branchLocations) {
            String folder = location.substring("classpath:".length());          // db/common
            try (Stream<Path> found = Files.walk(mainDir)) {
                found.filter(Files::isDirectory)
                        .filter(dir -> dir.toString().replace('\\', '/').endsWith("/src/main/resources/" + folder))
                        .sorted()
                        .forEach(dir -> result.add("filesystem:" + dir.toAbsolutePath()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return result;
    }

    private static Flyway flyway(String url, String user, String password, List<String> locations) {
        return Flyway.configure().dataSource(url, user, password).locations(locations.toArray(String[]::new))
                .cleanDisabled(true).load();
    }
}
