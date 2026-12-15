package com.sparta.platform.grpc;

import java.util.Set;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.error.Unavailability;

import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.grpc.server.exception.GrpcExceptionHandler;

/**
 * The gRPC side of SpartaExceptionHandler (PLT-03): every exception a gRPC method throws leaves the
 * service through GrpcErrorMapper, so the caller gets the catalogue code back. It has the lowest order,
 * so a feature's own GrpcExceptionHandler is asked first.
 * <ul>
 * <li>SpartaException: its own code; 4xx-like codes logged as request.rejected at INFO.</li>
 * <li>A failed call to another service that was not caught: the code that service sent is passed on.</li>
 * <li>A lost version check: EDIT_CONFLICT. A down database or Redis: SERVICE_UNAVAILABLE.</li>
 * <li>Anything else is a bug: INTERNAL_ERROR, logged at ERROR with the stack trace, which never
 * leaves the service.</li>
 * </ul>
 */
public class SpartaGrpcExceptionHandler implements GrpcExceptionHandler, Ordered {

    private static final Logger log = LoggerFactory.getLogger(SpartaGrpcExceptionHandler.class);

    /** Matched by name, so services without JPA need none of these classes. */
    private static final Set<String> EDIT_CONFLICTS = Set.of(
            "org.springframework.dao.OptimisticLockingFailureException",
            "jakarta.persistence.OptimisticLockException");

    @Override
    public StatusException handleException(@NonNull Throwable exception) {
        return GrpcErrorMapper.toStatus(toSpartaException(exception));
    }

    static SpartaException toSpartaException(Throwable exception) {
        if (exception instanceof SpartaException sparta) {
            logRejected(sparta);
            return sparta;
        }
        if (exception instanceof StatusRuntimeException call) {
            SpartaException passedOn = GrpcErrorMapper.toException(call);
            if (passedOn.code() == ErrorCode.INTERNAL_ERROR) {
                logFailure(exception);
            } else {
                logRejected(passedOn);
            }
            return passedOn;
        }
        if (isA(exception)) {
            log.atInfo().addKeyValue("event", "edit.conflict").log("edit.conflict");
            return new SpartaException(ErrorCode.EDIT_CONFLICT);
        }
        if (Unavailability.isUnavailable(exception)) {
            log.atWarn().addKeyValue("event", "dependency.unavailable")
                    .addKeyValue("exception", exception.getClass().getName())
                    .log("dependency.unavailable");
            return new SpartaException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        logFailure(exception);
        return new SpartaException(ErrorCode.INTERNAL_ERROR);
    }

    private static void logRejected(SpartaException e) {
        if (e.code() == ErrorCode.INTERNAL_ERROR) {
            logFailure(e);
            return;
        }
        var event = e.code().httpStatus() < 500 ? log.atInfo() : log.atWarn();
        event.addKeyValue("event", "request.rejected").addKeyValue("errorCode", e.code().name())
                .addKeyValue("field", e.field()).log("request.rejected");
    }

    private static void logFailure(Throwable exception) {
        log.atError().setCause(exception).addKeyValue("event", "request.failed").log("request.failed");
    }

    private static boolean isA(Throwable exception) {
        for (Class<?> c = exception.getClass(); c != null; c = c.getSuperclass()) {
            if (SpartaGrpcExceptionHandler.EDIT_CONFLICTS.contains(c.getName())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
