package com.sparta.platform.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateOutput;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;

/** Only library migrations (V0_x) may run out of order on top of main's (CON-04, PLT-09). */
class MigrationUpgradeTest {

    static final MigrationVersion MAIN_AT_V3 = MigrationVersion.fromVersion("3");

    static MigrateResult applied(String... versions) {
        MigrateResult result = new MigrateResult("test", "db", "public", "PostgreSQL");
        for (String version : versions) {
            MigrateOutput output = new MigrateOutput();
            output.version = version;
            output.filepath = "V" + version + "__x.sql";
            result.migrations.add(output);
        }
        return result;
    }

    @Test
    void aLateLibraryMigrationMayRunOutOfOrder() {   // V0_6 after hello's V1 to V3
        assertThatCode(() -> MigrationUpgrade.assertOnlyLibraryMigrationsRanOutOfOrder(applied("0.6"), MAIN_AT_V3))
                .doesNotThrowAnyException();
    }

    @Test
    void newServiceMigrationsAboveMainsLatestAreFine() {
        assertThatCode(() -> MigrationUpgrade.assertOnlyLibraryMigrationsRanOutOfOrder(applied("4", "5"), MAIN_AT_V3))
                .doesNotThrowAnyException();
    }

    @Test
    void aServiceMigrationBelowMainsLatestFailsNamingIt() {
        assertThatThrownBy(() -> MigrationUpgrade.assertOnlyLibraryMigrationsRanOutOfOrder(
                applied("0.6", "2.1", "4"), MAIN_AT_V3))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("V2.1")
                .hasMessageNotContaining("V0.6")
                .hasMessageNotContaining("V4 ");
    }

    @Test
    void onAnEmptyMainNothingIsOutOfOrder() {
        assertThatCode(() -> MigrationUpgrade.assertOnlyLibraryMigrationsRanOutOfOrder(applied("0.1", "1"),
                MigrationVersion.EMPTY)).doesNotThrowAnyException();
    }

    @Test
    void repeatableMigrationsHaveNoVersionAndAreSkipped() {
        assertThatCode(() -> MigrationUpgrade.assertOnlyLibraryMigrationsRanOutOfOrder(applied(""), MAIN_AT_V3))
                .doesNotThrowAnyException();
    }

    @Test
    void libraryMeansMajorVersionZero() {
        assertThat(MigrationUpgrade.isLibrary(MigrationVersion.fromVersion("0.6"))).isTrue();
        assertThat(MigrationUpgrade.isLibrary(MigrationVersion.fromVersion("1"))).isFalse();
        assertThat(MigrationUpgrade.isLibrary(MigrationVersion.fromVersion("10.0"))).isFalse();
    }
}
