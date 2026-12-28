package com.sparta.account.user;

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

    /** A user's status and role. */
    public record StatusAndRole(UserStatus status, Role role) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate readOnly;

    public UserStatusReader(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
    }

    /** The user's status and role; empty when no user has this id. */
    public Optional<StatusAndRole> read(UUID userId) {
        return readOnly.execute(tx -> {
            // set_config(..., true) is SET LOCAL: the 500 ms end with this transaction.
            jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class, TIMEOUT_MS);
            return jdbc.query("SELECT status, role FROM users WHERE id = ?", rows -> rows.next()
                    ? Optional.of(new StatusAndRole(UserStatus.valueOf(rows.getString(1)),
                            Role.valueOf(rows.getString(2))))
                    : Optional.<StatusAndRole>empty(), userId);
        });
    }
}
