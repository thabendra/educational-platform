package com.sparta.account.user;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.sparta.account.jwt.Role;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reads a user's status and role, what every refresh checks again (ACC-02, NFR-SE-20), within 500 ms (the spec's
 * resilience table; the platform's 5 s statement_timeout is for every query). JDBC's query timeout counts whole
 * seconds, so the read sets PostgreSQL's statement_timeout for its own transaction only (SET LOCAL). A slower read is
 * cancelled (SQL state 57014) and the request gets 503 SERVICE_UNAVAILABLE.
 */
@Component
public class UserStatusReader {

    /** The spec's limit for this read (ACC-02 resilience: Account DB, status read). */
    static final String TIMEOUT_MS = "500";

    /**
     * A user's status and role, and when their password last changed (null: never, ACC-10). A session made before
     * passwordChangedAt ends at its next refresh (ACC-02's backstop, FR-FP-06).
     */
    public record StatusAndRole(UserStatus status, Role role, Instant passwordChangedAt) {

        /** A user whose password never changed. */
        public StatusAndRole(UserStatus status, Role role) {
            this(status, role, null);
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate readOnly;

    public UserStatusReader(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
    }

    /** The user's status, role and password_changed_at; empty when no user has this id. */
    public Optional<StatusAndRole> read(UUID userId) {
        return readOnly.execute(tx -> {
            // set_config(..., true) is SET LOCAL: the 500 ms end with this transaction.
            jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class, TIMEOUT_MS);
            return jdbc.query("SELECT status, role, password_changed_at FROM users WHERE id = ?", rows -> rows.next()
                    ? Optional.of(new StatusAndRole(UserStatus.valueOf(rows.getString(1)),
                            Role.valueOf(rows.getString(2)), changedAt(rows.getTimestamp(3))))
                    : Optional.<StatusAndRole>empty(), userId);
        });
    }

    private static Instant changedAt(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
