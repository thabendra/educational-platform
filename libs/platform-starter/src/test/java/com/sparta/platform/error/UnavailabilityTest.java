package com.sparta.platform.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.net.SocketException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import org.junit.jupiter.api.Test;

class UnavailabilityTest {

    @Test
    void connectionProblemsAreUnavailable() {
        assertThat(Unavailability.isUnavailable(new RuntimeException(new SQLTransientConnectionException("timeout"))))
                .isTrue();
        assertThat(Unavailability.isUnavailable(new RuntimeException(new ConnectException("refused")))).isTrue();
        assertThat(Unavailability.isUnavailable(new RuntimeException(new SocketException("reset")))).isTrue();
    }

    @Test
    void sqlStatesForLostConnectionsShutdownAndStatementTimeoutAreUnavailable() {
        assertThat(Unavailability.isUnavailable(new RuntimeException(new SQLException("io", "08006")))).isTrue();
        assertThat(Unavailability.isUnavailable(new SQLException("admin shutdown", "57P01"))).isTrue();
        assertThat(Unavailability.isUnavailable(new SQLException("statement timeout", "57014"))).isTrue();
    }

    @Test
    void lostConnectionHiddenBehindAFailedRollbackIsUnavailable() {
        // What JPA throws when PostgreSQL stops mid-transaction (seen in the hello outage test).
        var original = new SQLException("An I/O error occurred while sending to the backend", "08006",
                new SocketException("aborted"));
        var rollback = new RuntimeException("Unable to rollback against JDBC Connection",
                new SQLException("Connection is closed"));
        rollback.addSuppressed(original);
        assertThat(Unavailability.isUnavailable(rollback)).isTrue();
    }

    @Test
    void rollbackOnAConnectionHikariEvictedIsUnavailable() {
        // What Spring throws when PostgreSQL stops mid-transaction: the original I/O error is only logged.
        var closed = new SQLException("Connection is closed");
        closed.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("com.zaxxer.hikari.pool.ProxyConnection$ClosedConnection",
                    "lambda$getClosedConnection$0", "ProxyConnection.java", 559)});
        assertThat(Unavailability.isUnavailable(
                new RuntimeException("Unable to rollback against JDBC Connection", closed))).isTrue();
    }

    @Test
    void bugsAreNotUnavailable() {
        assertThat(Unavailability.isUnavailable(new IllegalStateException("bug"))).isFalse();
        assertThat(Unavailability.isUnavailable(new SQLException("unique violation", "23505"))).isFalse();
        assertThat(Unavailability.isUnavailable(new SQLException("syntax", "42601"))).isFalse();
    }
}
