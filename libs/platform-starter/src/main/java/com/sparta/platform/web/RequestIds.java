package com.sparta.platform.web;

import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.id.Ids;

/**
 * Request ids (NFR-MA-01): a caller's id is kept only when it is a valid UUID, otherwise a new UUIDv7
 * is made. Only valid UUIDs ever reach the logs, so the header cannot inject text into them.
 */
public final class RequestIds {

    public static final String HEADER = "X-Request-Id";
    public static final String GRPC_METADATA_KEY = "x-request-id";
    /** Log context (MDC) key; the agent copies it into every OTLP log record under this name (PLT-08). */
    public static final String MDC_KEY = CallerContext.MDC_REQUEST_ID;
    public static final String ATTRIBUTE = RequestIds.class.getName() + ".requestId";

    private static final Pattern UUID_TEXT =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private RequestIds() {
    }

    /** The given id when it is a valid UUID, otherwise a new UUIDv7. */
    public static String acceptOrCreate(String given) {
        return isValid(given) ? given : newId();
    }

    public static boolean isValid(String id) {
        return id != null && UUID_TEXT.matcher(id).matches();
    }

    /** A new UUIDv7, made the same way as every other id ({@link Ids#newId()}). */
    public static String newId() {
        return Ids.newId().toString();
    }

    /** The request id the filter gave this request, or a new one if the filter did not run. */
    public static String of(HttpServletRequest request) {
        Object id = request.getAttribute(ATTRIBUTE);
        return id instanceof String s ? s : newId();
    }
}
