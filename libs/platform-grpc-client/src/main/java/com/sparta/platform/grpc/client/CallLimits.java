package com.sparta.platform.grpc.client;

import io.grpc.Status;
import java.time.Duration;
import java.util.Set;

/**
 * The limits of a gRPC call, as client-policies.yaml gives them: every call has a deadline, retries only for the
 * listed codes, a circuit breaker per target service and a bulkhead.
 *
 * @param deadline       how long the caller waits, all attempts included
 * @param retry          when to try again
 * @param circuitBreaker when to stop calling a failing service for a while
 * @param bulkhead       how many calls may wait on one target service at a time
 */
public record CallLimits(Duration deadline, Retry retry, CircuitBreaker circuitBreaker, Bulkhead bulkhead) {

    /**
     * @param onlyFor     the status codes that are retried (UNAVAILABLE); never a business error
     * @param maxAttempts attempts in all, the first included (2 = one retry)
     * @param backoff     the wait before a retry
     * @param jitter      whether the wait is randomised, so callers don't retry in step
     * @param readsOnly   whether only reads are retried (a write is never repeated by the client)
     */
    public record Retry(Set<Status.Code> onlyFor, int maxAttempts, Duration backoff, boolean jitter,
                        boolean readsOnly) {
        public Retry {
            onlyFor = Set.copyOf(onlyFor);
        }
    }

    /**
     * @param countAs                      the status codes counted as failures
     * @param openAfterConsecutiveFailures failures in a row that open the breaker
     * @param openFor                      how long it stays open (calls fail at once)
     * @param halfOpenTestCalls            calls let through to test the service before it closes again
     */
    public record CircuitBreaker(Set<Status.Code> countAs, int openAfterConsecutiveFailures, Duration openFor,
                                 int halfOpenTestCalls) {
        public CircuitBreaker {
            countAs = Set.copyOf(countAs);
        }
    }

    /** @param maxConcurrentCalls calls at a time from one caller pod to one target service */
    public record Bulkhead(int maxConcurrentCalls) {
    }
}
