/**
 * SPARTA gRPC client (CON-02): every call between services is made with its policy from
 * {@code contracts/proto/client-policies.yaml} (deadline, retry, circuit breaker, bulkhead, what to do on failure).
 * {@link com.sparta.platform.grpc.client.ClientPolicies} reads and checks that file.
 */
package com.sparta.platform.grpc.client;
