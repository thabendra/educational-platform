package com.sparta.platform.grpc.client;

/**
 * How one service calls one method of another: an entry of {@code service-to-service} in client-policies.yaml,
 * merged with its defaults.
 *
 * @param caller    the calling service, as its OTEL_SERVICE_NAME (chat)
 * @param method    the full gRPC method name (sparta.engagement.v1.FriendService/AreFriends)
 * @param limits    deadline, retry, circuit breaker and bulkhead
 * @param onFailure what the caller does when the call fails after its retries
 */
public record ClientPolicy(String caller, String method, CallLimits limits, OnFailure onFailure) {

    /** What the caller does when the call fails. The caller applies it, in its own spec. */
    public enum OnFailure {
        /** Refuse what was asked, with the error code the caller's spec names (FRIEND_CHECK_UNAVAILABLE). */
        FAIL_CLOSED,
        /** Answer without that part (the home feed without its subscriptions section). */
        FAIL_OPEN,
        /** Leave the work for later: the message comes back, the job runs again. */
        RETRY_LATER
    }
}
