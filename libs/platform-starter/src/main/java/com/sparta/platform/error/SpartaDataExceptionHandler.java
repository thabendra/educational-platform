package com.sparta.platform.error;

import jakarta.persistence.OptimisticLockException;

import com.sparta.platform.core.data.Constraints;
import com.sparta.platform.core.error.ErrorCode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;

/**
 * Database errors a feature did not handle itself (PLT-03). Registered only in services that use JPA.
 * It runs just before SpartaExceptionHandler, whose catch-all would otherwise take these.
 * <ul>
 * <li>A lost version check (two saves at once) → 409 EDIT_CONFLICT, logged as edit.conflict.</li>
 * <li>A broken constraint the feature did not turn into its own code → 500 INTERNAL_ERROR. The
 * constraint name goes to the log only, and the database's message (which may hold the duplicate
 * value) is not logged at all.</li>
 * </ul>
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE - 1)
public class SpartaDataExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(SpartaDataExceptionHandler.class);

    @ExceptionHandler({OptimisticLockingFailureException.class, OptimisticLockException.class})
    public ResponseEntity<Object> handleEditConflict(Exception ex, WebRequest request) {
        String table = null;
        Object id = null;
        if (ex instanceof ObjectOptimisticLockingFailureException o) {
            table = o.getPersistentClassName();
            id = o.getIdentifier();
        } else if (ex instanceof OptimisticLockException o && o.getEntity() != null) {
            table = o.getEntity().getClass().getName();
        }
        log.atInfo().addKeyValue("event", "edit.conflict")
                .addKeyValue("table", table != null ? table.substring(table.lastIndexOf('.') + 1) : null)
                .addKeyValue("id", id != null ? String.valueOf(id) : null)
                .log("edit.conflict");
        return SpartaExceptionHandler.reply(ErrorCode.EDIT_CONFLICT, null, null, new HttpHeaders(), request);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Object> handleUnhandledConstraint(DataIntegrityViolationException ex, WebRequest request) {
        log.atError().addKeyValue("event", "constraint.unhandled")
                .addKeyValue("constraint", Constraints.name(ex).orElse("unknown"))
                .addKeyValue("exception", ex.getClass().getName())
                .log("constraint.unhandled");
        return SpartaExceptionHandler.reply(ErrorCode.INTERNAL_ERROR, null, null, new HttpHeaders(), request);
    }
}
