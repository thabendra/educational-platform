package com.sparta.platform.web;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Request ids (NFR-MA-01): a caller's id is kept only when it is a valid UUID, otherwise a new UUIDv7
 * is made. Only valid UUIDs ever reach the logs, so the header cannot inject text into them.
 */
public final class RequestIds {

    public static final String HEADER = "X-Request-Id";
    public static final String GRPC_METADATA_KEY = "x-request-id";
    /** MDC key and request attribute name. */
    public static final String MDC_KEY = "requestId";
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

    /** A new UUIDv7 (RFC 9562): 48-bit Unix milliseconds, version 7, variant 10, 74 random bits. */
    public static String newId() {
        long millis = System.currentTimeMillis();
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long msb = (millis << 16) | 0x7000L | (random.nextLong() & 0x0FFFL);
        long lsb = (random.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
        return new UUID(msb, lsb).toString();
    }

    /** The request id the filter gave this request, or a new one if the filter did not run. */
    public static String of(HttpServletRequest request) {
        Object id = request.getAttribute(ATTRIBUTE);
        return id instanceof String s ? s : newId();
    }
}
