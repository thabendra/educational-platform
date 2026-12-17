package com.sparta.platform.core.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** SQL kept in .sql files, read once at start-up (PLT-04 decision C). */
class SqlFilesTest {

    private static final String FOLDER = "sql/sqlfiles-test";

    @Test
    void aStatementIsReadFromItsFileWithoutTheSurroundingBlankLines() {
        SqlFiles sql = SqlFiles.load(SqlFilesTest.class, FOLDER, "select-one");
        assertThat(sql.get("select-one"))
                .isEqualTo("-- a comment line stays: PostgreSQL ignores it\nSELECT :one AS one");
    }

    @Test
    void aMissingFileStopsStartUpNamingIt() {
        assertThatThrownBy(() -> SqlFiles.load(SqlFilesTest.class, FOLDER, "select-one", "nope"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SQL file not found on the classpath: sql/sqlfiles-test/nope.sql");
    }

    @Test
    void anEmptyFileStopsStartUpNamingIt() {
        assertThatThrownBy(() -> SqlFiles.load(SqlFilesTest.class, FOLDER, "empty"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SQL file is empty: sql/sqlfiles-test/empty.sql");
    }

    @Test
    void aNameThatWasNotLoadedIsRefused() {
        SqlFiles sql = SqlFiles.load(SqlFilesTest.class, FOLDER, "select-one");
        assertThatThrownBy(() -> sql.get("insert"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sql/sqlfiles-test/insert.sql");
    }

    @Test
    void atLeastOneNameIsNeeded() {
        assertThatThrownBy(() -> SqlFiles.load(SqlFilesTest.class, FOLDER))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
