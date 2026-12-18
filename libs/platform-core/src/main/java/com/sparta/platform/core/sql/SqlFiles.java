package com.sparta.platform.core.sql;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SQL statements kept in .sql files on the classpath, not in Java text: {@code <folder>/<name>.sql}.
 * All files are read once, when the owner is made, so a missing or empty file stops start-up naming it,
 * never a request later. Statements use named parameters ({@code :name}) for a NamedParameterJdbcTemplate.
 *
 * <pre>{@code
 * SqlFiles sql = SqlFiles.load(Outbox.class, "sql/outbox", "insert");
 * jdbc.update(sql.get("insert"), params);
 * }</pre>
 */
public final class SqlFiles {

    private final String folder;
    private final Map<String, String> statements;

    private SqlFiles(String folder, Map<String, String> statements) {
        this.folder = folder;
        this.statements = statements;
    }

    /** Reads {@code <folder>/<name>.sql} for every name, with the class loader of {@code owner}. */
    public static SqlFiles load(Class<?> owner, String folder, String... names) {
        if (names.length == 0) {
            throw new IllegalArgumentException("no SQL file names given for " + folder);
        }
        Map<String, String> statements = new LinkedHashMap<>();
        for (String name : names) {
            String path = folder + "/" + name + ".sql";
            try (InputStream in = owner.getClassLoader().getResourceAsStream(path)) {
                if (in == null) {
                    throw new IllegalStateException("SQL file not found on the classpath: " + path);
                }
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
                if (text.isEmpty()) {
                    throw new IllegalStateException("SQL file is empty: " + path);
                }
                statements.put(name, text);
            } catch (IOException e) {
                throw new UncheckedIOException("SQL file could not be read: " + path, e);
            }
        }
        return new SqlFiles(folder, Map.copyOf(statements));
    }

    /** The statement of {@code <name>.sql}; only names given to {@link #load} exist. */
    public String get(String name) {
        String statement = statements.get(name);
        if (statement == null) {
            throw new IllegalArgumentException("SQL file " + folder + "/" + name + ".sql was not loaded");
        }
        return statement;
    }
}
