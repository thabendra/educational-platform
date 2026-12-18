package com.sparta.platform.outbox;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.platform.core.sql.SqlFiles;

/**
 * Every database step of the relay (PLT-04), one statement each, so every step is its own short transaction
 * and no lock is held while the relay talks to the broker. The SQL is in {@code sql/outbox/*.sql}.
 *
 * <p>Call it outside any transaction: the claim then commits at once, which is what makes its lease visible to
 * the other pods straight away; the mark is its own short transaction.
 */
class OutboxStore {

    /**
     * A row the broker refused: why, and how long it waits before its next try.
     *
     * @param giveUpAfter for email rows: how long after it was written the row is given up (§5.6: 24 h);
     *                    null for event rows, which are never given up
     */
    record Refusal(UUID id, String error, Duration retryAfter, Duration giveUpAfter) {

        /** An event row's refusal: retried forever. */
        Refusal(UUID id, String error, Duration retryAfter) {
            this(id, error, retryAfter, null);
        }
    }

    /** An email row given up by this mark: failed_at is set and it is never tried again. */
    record GivenUp(UUID id, int attempts, String destination) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final SqlFiles sql;

    OutboxStore(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.sql = SqlFiles.load(OutboxStore.class, "sql/outbox", "claim", "mark_published", "mark_refused",
                "mark_refused_email");
    }

    /**
     * Writes the broker's answer back in one short transaction (main flow step 6): accepted rows become published,
     * refused rows get one more attempt, their reason and their next try. Rows another pod already published are
     * left alone, so each row is marked once. A refused email row still refused after its give-up time is marked
     * failed (§5.6).
     *
     * @return the email rows given up by this mark (empty almost always)
     */
    List<GivenUp> mark(Set<UUID> published, List<Refusal> refused) {
        if (published.isEmpty() && refused.isEmpty()) {
            return List.of();
        }
        List<Refusal> events = refused.stream().filter(no -> no.giveUpAfter() == null).toList();
        List<Refusal> emails = refused.stream().filter(no -> no.giveUpAfter() != null).toList();
        return transaction.execute(status -> {
            if (!published.isEmpty()) {
                // One statement for all accepted rows: the common case, and the relay's catch-up speed.
                jdbc.update(sql.get("mark_published"), new MapSqlParameterSource("ids", List.copyOf(published)));
            }
            if (!events.isEmpty()) {
                jdbc.batchUpdate(sql.get("mark_refused"), events.stream()
                        .map(OutboxStore::refusal)
                        .toArray(SqlParameterSource[]::new));
            }
            List<GivenUp> givenUp = new ArrayList<>();
            for (Refusal email : emails) {                   // few: Account's notice emails only
                jdbc.query(sql.get("mark_refused_email"),
                        refusal(email).addValue("giveUpSeconds", email.giveUpAfter().toMillis() / 1000.0),
                        rs -> {
                            if (rs.getBoolean("given_up")) {
                                givenUp.add(new GivenUp(rs.getObject("id", UUID.class), rs.getInt("attempts"),
                                        rs.getString("destination")));
                            }
                        });
            }
            return givenUp;
        });
    }

    private static MapSqlParameterSource refusal(Refusal no) {
        return new MapSqlParameterSource("id", no.id())
                .addValue("error", no.error() == null ? "unknown error" : no.error())
                .addValue("retryAfterSeconds", no.retryAfter().toMillis() / 1000.0);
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
