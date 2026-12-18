package com.sparta.platform.outbox;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import com.sparta.platform.core.sql.SqlFiles;

/**
 * Every database step of the relay (PLT-04), one statement each, so every step is its own short transaction
 * and no lock is held while the relay talks to the broker. The SQL is in {@code sql/outbox/*.sql}.
 *
 * <p>Call it outside any transaction: each statement then commits at once, which is what makes a claim's
 * lease visible to the other pods straight away.
 */
class OutboxStore {

    private final NamedParameterJdbcTemplate jdbc;
    private final SqlFiles sql;

    OutboxStore(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.sql = SqlFiles.load(OutboxStore.class, "sql/outbox", "claim");
    }

    /**
     * Claims up to {@code batchSize} due rows, oldest first, and hides them from the other pods for
     * {@code lease} (main flow step 4). Rows another pod is claiming at the same moment are skipped. When this
     * pod dies before marking them, the lease runs out and another pod claims them again (at least once).
     *
     * @return the claimed rows, oldest first; empty when nothing is due
     */
    List<OutboxRow> claim(int batchSize, Duration lease) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive: " + batchSize);
        }
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("lease must be positive: " + lease);
        }
        return jdbc.query(sql.get("claim"), new MapSqlParameterSource()
                        .addValue("batchSize", batchSize)
                        .addValue("leaseSeconds", lease.toMillis() / 1000.0),
                OutboxStore::row);
    }

    private static OutboxRow row(ResultSet rs, int rowNum) throws SQLException {
        return new OutboxRow(
                rs.getObject("id", UUID.class),
                rs.getString("destination"),
                rs.getString("type"),
                rs.getInt("schema_version"),
                rs.getObject("aggregate_id", UUID.class),
                rs.getLong("aggregate_version"),
                rs.getObject("request_id", UUID.class),
                rs.getString("traceparent"),
                rs.getString("payload"),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                rs.getInt("attempts"));
    }
}
