package com.sparta.engagement;

import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.testing.MigrationUpgrade;

/**
 * PLT-09 migration check: main's migrations on an empty PostgreSQL, then this branch's (an upgrade, not only a
 * fresh install). The build extracts main's migrations before the tests (task extractMainMigrations).
 */
@Testcontainers
class MigrationUpgradeTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("engagement");

    @Test
    void mainsMigrationsThenThisBranchsApplyCleanly() {
        MigrationUpgrade.check(db.getJdbcUrl(), db.getUsername(), db.getPassword());
    }
}
