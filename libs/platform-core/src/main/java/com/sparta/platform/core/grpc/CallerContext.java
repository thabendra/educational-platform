package com.sparta.platform.core.grpc;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

import io.grpc.Context;
import io.grpc.Metadata;

/**
 * Who a gRPC call is for (CON-02, A-14): the user and role GraphQL acts for, and the request id, carried as the
 * metadata {@code x-user-id}, {@code x-user-role} and {@code x-request-id}.
 *
 * <p>A server reads it with {@link #current()} (the starter's server interceptor fills it from the headers). GraphQL
 * sets it around its calls with {@link #run} or {@link #call}; the client of libs/platform-grpc-client sends it on.
 * Only GraphQL passes a user on: a service calling another sends the request id only (the spec's threat "a pod fakes
 * x-user-id"). Values that are not well formed are dropped, so header text never reaches the logs.
 *
 * @param userId    the user's id (a UUID), or null when the call is for no user
 * @param role      the user's role (CUSTOMER, VENDOR, ...), or null
 * @param requestId the request id (a UUID), or null outside a request
 */
public record CallerContext(String userId, String role, String requestId) {

    public static final Metadata.Key<String> USER_ID = Metadata.Key.of("x-user-id", Metadata.ASCII_STRING_MARSHALLER);
    public static final Metadata.Key<String> USER_ROLE =
            Metadata.Key.of("x-user-role", Metadata.ASCII_STRING_MARSHALLER);
    public static final Metadata.Key<String> REQUEST_ID =
            Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER);
    /** The log context (MDC) key of the request id (PLT-01, PLT-08). */
    public static final String MDC_REQUEST_ID = "request_id";

    /** No user, no request. */
    public static final CallerContext NONE = new CallerContext(null, null, null);

    private static final Context.Key<CallerContext> KEY = Context.key("sparta-caller");
    private static final Pattern ROLE_FORMAT = Pattern.compile("[A-Z][A-Z_]{0,31}");

    public CallerContext {
        userId = uuid(userId);
        role = userId != null && role != null && ROLE_FORMAT.matcher(role).matches() ? role : null;
        requestId = uuid(requestId);
    }

    /** A caller for a user (GraphQL, for the logged-in user). */
    public static CallerContext of(String userId, String role, String requestId) {
        return new CallerContext(userId, role, requestId);
    }

    /** The caller of the gRPC call being served, or set by {@link #run}; {@link #NONE} when there is none. */
    public static CallerContext current() {
        CallerContext caller = KEY.get();
        return caller != null ? caller : NONE;
    }

    /** The caller as a call's headers give it. */
    public static CallerContext fromHeaders(Metadata headers) {
        return new CallerContext(headers.get(USER_ID), headers.get(USER_ROLE), headers.get(REQUEST_ID));
    }

    /** Whether the call is for a user. */
    public boolean hasUser() {
        return userId != null;
    }

    /** The same caller with another request id (the server's own, when the call came without one). */
    public CallerContext withRequestId(String id) {
        return new CallerContext(userId, role, id);
    }

    /** {@code context} with this caller in it. */
    public Context attachTo(Context context) {
        return context.withValue(KEY, this);
    }

    /** Runs {@code work} as this caller: the gRPC calls it makes carry it. */
    public void run(Runnable work) {
        attachTo(Context.current()).run(work);
    }

    /** Calls {@code work} as this caller. */
    public <T> T call(Callable<T> work) throws Exception {
        return attachTo(Context.current()).call(work);
    }

    private static String uuid(String text) {
        if (text == null || text.length() != 36) {
            return null;
        }
        try {
            return UUID.fromString(text).toString().equalsIgnoreCase(text) ? text : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
