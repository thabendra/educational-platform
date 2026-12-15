package com.sparta.platform.core.error;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The one way a feature reports a business error (PLT-03): a catalogue code, the request field that
 * caused it, and extra values the client may use (for example retryAfterSec). The transaction rolls
 * back, and the error mappers turn it into the same code on every channel.
 *
 * <p>The exception message names only the code and the field, never the detail values, because it
 * ends up in logs.
 */
public class SpartaException extends RuntimeException {

    private final ErrorCode code;
    private final String field;
    private final Map<String, Object> details;

    public SpartaException(ErrorCode code) {
        this(code, null, null, null);
    }

    public SpartaException(ErrorCode code, String field) {
        this(code, field, null, null);
    }

    /** {@code field} and {@code details} may be null. */
    public SpartaException(ErrorCode code, String field, Map<String, ?> details) {
        this(code, field, details, null);
    }

    public SpartaException(ErrorCode code, String field, Map<String, ?> details, Throwable cause) {
        super(describe(code, field), cause);
        this.code = code;
        this.field = field;
        this.details = details == null || details.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }

    private static String describe(ErrorCode code, String field) {
        Objects.requireNonNull(code, "code");
        return field == null ? code.name() : code.name() + " (field " + field + ")";
    }

    public ErrorCode code() {
        return code;
    }

    /** The request field that caused the error, or null. */
    public String field() {
        return field;
    }

    /** Extra values for the client, never null (empty when there are none). Read-only. */
    public Map<String, Object> details() {
        return details;
    }
}
