package com.sparta.platform.core.data;

import java.util.Optional;

import org.springframework.dao.DataIntegrityViolationException;

/**
 * Which database rule a failed write broke, so a feature can turn its own unique key into its own error
 * code (for example users_email_uk into EMAIL_ALREADY_REGISTERED). Any other violation stays an internal
 * error; its name is for the log only, never for the reply.
 */
public final class Constraints {

    private static final String PG_EXCEPTION = "org.postgresql.util.PSQLException";

    private Constraints() {
    }

    /** True when {@code e} was caused by the constraint or unique index called {@code constraintName}. */
    public static boolean violated(DataIntegrityViolationException e, String constraintName) {
        return name(e).filter(constraintName::equalsIgnoreCase).isPresent();
    }

    /**
     * The name of the broken constraint or unique index, when the cause tells it. Works for JPA saves
     * (Hibernate's exception) and plain JDBC (the PostgreSQL driver's exception).
     */
    public static Optional<String> name(DataIntegrityViolationException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.hibernate.exception.ConstraintViolationException h && h.getConstraintName() != null) {
                return Optional.of(h.getConstraintName());
            }
            if (PG_EXCEPTION.equals(t.getClass().getName())) {
                Optional<String> fromDriver = Postgres.constraint(t);
                if (fromDriver.isPresent()) {
                    return fromDriver;
                }
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return Optional.empty();
    }

    /** Loaded only when a PostgreSQL driver exception is seen, so the driver is on the class path then. */
    private static final class Postgres {
        static Optional<String> constraint(Throwable t) {
            var message = ((org.postgresql.util.PSQLException) t).getServerErrorMessage();
            return Optional.ofNullable(message == null ? null : message.getConstraint());
        }
    }
}
