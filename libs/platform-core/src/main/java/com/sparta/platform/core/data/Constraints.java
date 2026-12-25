package com.sparta.platform.core.data;

import java.util.Optional;

import org.springframework.dao.DataIntegrityViolationException;

/**
 * Which database rule a failed write broke, so a feature can turn its own unique key into its own error
 * code (for example users_email_uk into EMAIL_ALREADY_REGISTERED). Any other violation stays an internal
 * error; its name is for the log only, never for the reply. (PLT-09 AC-2 demo: only this comment changes.)
 */
public final class Constraints {

    private static final String HIBERNATE_EXCEPTION = "org.hibernate.exception.ConstraintViolationException";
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
            String type = t.getClass().getName();
            Optional<String> found = HIBERNATE_EXCEPTION.equals(type) ? Hibernate.constraint(t)
                    : PG_EXCEPTION.equals(type) ? Postgres.constraint(t)
                    : Optional.empty();
            if (found.isPresent()) {
                return found;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return Optional.empty();
    }

    // The nested classes are loaded only when such an exception is seen, so the library is on the
    // class path then; a service without Hibernate or the driver can still call name().

    private static final class Hibernate {
        static Optional<String> constraint(Throwable t) {
            return Optional.ofNullable(((org.hibernate.exception.ConstraintViolationException) t).getConstraintName());
        }
    }

    private static final class Postgres {
        static Optional<String> constraint(Throwable t) {
            var message = ((org.postgresql.util.PSQLException) t).getServerErrorMessage();
            return Optional.ofNullable(message == null ? null : message.getConstraint());
        }
    }
}
