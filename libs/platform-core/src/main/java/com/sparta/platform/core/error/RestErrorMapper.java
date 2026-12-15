package com.sparta.platform.core.error;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Turns an error into the REST reply (PLT-03): the HTTP status is {@code code.httpStatus()}, the body is
 * {@link ErrorReply} with the catalogue message, placeholders filled from the details. Nothing else from
 * the exception (its message, cause or stack trace) reaches the body.
 */
public final class RestErrorMapper {

    public static final String CHANNEL = "rest";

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
}
