package com.sparta.platform.core.error;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Turns an error into the REST reply (PLT-03): the HTTP status is {@code code.httpStatus()}, the body is
 * {@link ErrorReply} with the catalogue message, placeholders filled from the details. Nothing else from
 * the exception (its message, cause or stack trace) reaches the body.
 */
public final class RestErrorMapper {

    public static final String CHANNEL = "rest";
    /** The details key whose value, in whole seconds, also goes out as the Retry-After header (CON-03). */
    public static final String RETRY_AFTER_SEC = "retryAfterSec";

    private RestErrorMapper() {
    }

    public static ErrorReply toReply(SpartaException e, String requestId) {
        return toReply(e.code(), e.field(), e.details(), requestId);
    }

    /** For errors the platform finds itself (an unknown path, a bad body); {@code field}, {@code details} may be null. */
    public static ErrorReply toReply(ErrorCode code, String field, Map<String, ?> details, String requestId) {
        ErrorMetrics.count(code, CHANNEL);
        Map<String, Object> body = details == null || details.isEmpty() ? null : new LinkedHashMap<>(details);
        return new ErrorReply(new ErrorReply.Body(code.name(), ErrorMessages.render(code, details), field,
                requestId, body));
    }

    /**
     * The Retry-After header value (CON-03): details.retryAfterSec as whole seconds, rounded up, when it is a
     * number of 0 or more; else empty (no header).
     */
    public static Optional<String> retryAfter(Map<String, ?> details) {
        if (details == null || !(details.get(RETRY_AFTER_SEC) instanceof Number n)) {
            return Optional.empty();
        }
        double seconds = n.doubleValue();
        if (!(seconds >= 0) || Double.isInfinite(seconds)) {
            return Optional.empty();
        }
        return Optional.of(Long.toString((long) Math.ceil(seconds)));
    }
}
