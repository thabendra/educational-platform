package com.sparta.platform.error;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Decides whether an exception means "a dependency (PostgreSQL, Redis) is down or too slow right now".
 * Such a request gets 503 SERVICE_UNAVAILABLE; readiness and liveness are never affected (PLT-01).
 * Library classes are matched by name so the starter does not need JPA or Redis on its class path.
 * Used by the REST handlers and by SpartaGrpcExceptionHandler.
 */
public final class Unavailability {

    private static final Set<String> UNAVAILABLE = Set.of(
            "java.sql.SQLTransientConnectionException",
            "java.sql.SQLNonTransientConnectionException",
            "java.sql.SQLRecoverableException",
            "java.net.SocketException", // includes ConnectException: refused or reset
            "java.net.SocketTimeoutException",
            "org.springframework.dao.DataAccessResourceFailureException",
            "org.springframework.dao.QueryTimeoutException",
            "org.springframework.transaction.CannotCreateTransactionException",
            "org.hibernate.exception.JDBCConnectionException",
            "org.springframework.data.redis.RedisConnectionFailureException",
            "io.lettuce.core.RedisCommandTimeoutException");

    private Unavailability() {
    }

    /**
     * Looks through causes and suppressed exceptions: when a connection breaks mid-transaction, the
     * thrown exception is often the failed rollback, with the real I/O error attached as suppressed.
     */
    public static boolean isUnavailable(Throwable ex) {
        return isUnavailable(ex, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static boolean isUnavailable(Throwable t, Set<Throwable> seen) {
        if (t == null || !seen.add(t)) {
            return false;
        }
        if (t instanceof SQLException sql && (isUnavailableState(sql.getSQLState()) || fromEvictedConnection(sql))) {
            return true;
        }
        for (Class<?> c = t.getClass(); c != null; c = c.getSuperclass()) {
            if (UNAVAILABLE.contains(c.getName())) {
                return true;
            }
        }
        for (Throwable suppressed : t.getSuppressed()) {
            if (isUnavailable(suppressed, seen)) {
                return true;
            }
        }
        return isUnavailable(t.getCause(), seen);
    }

    /**
     * "Connection is closed" thrown by Hikari's stand-in for a connection it has evicted because the
     * connection broke. When PostgreSQL goes away mid-transaction, Spring throws this failed rollback
     * and only logs the original I/O error, so this is the one sign left that the database is down.
     */
    static boolean fromEvictedConnection(SQLException ex) {
        StackTraceElement[] stack = ex.getStackTrace();
        return stack.length > 0 && stack[0].getClassName().startsWith(HIKARI_CLOSED_CONNECTION);
    }

    private static final String HIKARI_CLOSED_CONNECTION = "com.zaxxer.hikari.pool.ProxyConnection$ClosedConnection";

    /**
     * SQL states: class 08 is a lost or refused connection; 57P01-57P03 the server shutting down or
     * starting; 57014 a statement cancelled by statement_timeout (shared.service.db-statement-timeout-ms).
     */
    static boolean isUnavailableState(String state) {
        return state != null && (state.startsWith("08") || state.startsWith("57P") || state.equals("57014"));
    }
}
