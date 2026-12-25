package com.sparta.platform.grpc.client;

import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.grpc.client.ClientPolicies.GraphqlCall;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptors;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.MethodDescriptor;
import io.grpc.ServiceDescriptor;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.AbstractStub;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The one way a SPARTA service gets a gRPC client (CON-02): every call is made with its policy from
 * client-policies.yaml, for this service as the caller.
 *
 * <pre>{@code
 * FriendServiceGrpc.FriendServiceBlockingStub friends = clients.get(FriendServiceGrpc.FriendServiceBlockingStub.class);
 * friends.areFriends(request);   // deadline 1 s, retry on UNAVAILABLE, breaker and bulkhead of engagement
 * }</pre>
 *
 * <p>Per call, in this order: the bulkhead of the target service (a call over its limit is refused at once), its
 * circuit breaker (open: refused at once, no network call), the policy's deadline (or the caller's, if shorter: a
 * deadline that came with the request is never outlived), then the call, tried again after a backoff while it fails
 * with a code of {@code retry.onlyFor} and attempts and deadline are left. A refusal is UNAVAILABLE, like an outage,
 * so the caller's onFailure applies.
 *
 * <p>The breaker and the bulkhead are per target service (engagement), shared by its methods and sized from the
 * defaults; deadline and retry are per method. Only the codes of {@code circuitBreaker.countAs} count as failures: a
 * NOT_FOUND is an answer. {@code grpc.client.breaker.state{caller, target}} is 0 closed, 1 open, 2 half-open.
 *
 * <p>Every call carries x-request-id, and when GraphQL calls x-user-id and x-user-role, from {@link
 * com.sparta.platform.core.grpc.CallerContext#current()} (CallerMetadata).
 *
 * <p>The channels come from {@code channels} (target service → channel): the Kubernetes Service in the cluster, a
 * {@code GrpcStub} in tests. They should have gRPC's own retry off, so attempts are only the policy's.
 */
public final class GrpcClients implements AutoCloseable {

    /** GraphQL's kind of call ({@code stub.withOption(GRAPHQL_CALL, GraphqlCall.QUERY)}): required when it calls. */
    public static final CallOptions.Key<GraphqlCall> GRAPHQL_CALL = CallOptions.Key.create("sparta-graphql-call");

    static final String BREAKER_STATE = "grpc.client.breaker.state";
    private static final String GRAPHQL = "graphql";

    private final String caller;
    private final ClientPolicies policies;
    private final Function<String, ? extends Channel> channels;
    private final MeterRegistry meters;
    private final Map<String, TargetGuard> guards = new ConcurrentHashMap<>();
    private final ScheduledExecutorService retries = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "grpc-client-retry");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * @param caller   this service's name, as OTEL_SERVICE_NAME (chat)
     * @param policies the checked policies
     * @param channels the channel to a target service, by its name (engagement)
     * @param meters   where the breaker state is shown
     */
    public GrpcClients(String caller, ClientPolicies policies, Function<String, ? extends Channel> channels,
                       MeterRegistry meters) {
        if (caller == null || caller.isBlank()) {
            throw new IllegalArgumentException("GrpcClients needs the caller's name (OTEL_SERVICE_NAME)");
        }
        this.caller = caller;
        this.policies = policies;
        this.channels = channels;
        this.meters = meters;
    }

    /**
     * A stub of the given type (FriendServiceGrpc.FriendServiceBlockingStub, or its future or async stub) with the
     * policies applied. Fails when this caller has no policy for any method of that service (AC-3): a client
     * nobody may use is a mistake found at start-up. A call to one of its methods without a policy fails at once,
     * naming the method.
     */
    public <T extends AbstractStub<T>> T get(Class<T> stubType) {
        Class<?> grpc = stubType.getEnclosingClass();
        ServiceDescriptor service = serviceOf(stubType, grpc);
        if (!caller.equals(GRAPHQL)) {
            List<String> methods = service.getMethods().stream().map(MethodDescriptor::getFullMethodName).toList();
            boolean any = policies.serviceToService().stream()
                    .anyMatch(p -> p.caller().equals(caller) && methods.contains(p.method()));
            if (!any) {
                throw new IllegalStateException("no policy in client-policies.yaml for caller " + caller
                        + " on any method of " + service.getName() + " (" + String.join(", ", methods)
                        + "): add an entry under service-to-service (CON-02)");
            }
        }
        String target = targetOf(service.getName());
        // The headers are set first, so every attempt and the failure log carry them.
        Channel guarded = ClientInterceptors.intercept(new PolicyChannel(channels.apply(target), guard(target)),
                new CallerMetadata(caller.equals(GRAPHQL)));
        return newStub(stubType, grpc, guarded);
    }

    /**
     * Makes a call and gives its reply, or throws the SPARTA error it ended with (CON-02 AC-6): the code, field and
     * details the server threw, or SERVICE_UNAVAILABLE for an outage, a timeout or a refusal of the breaker or the
     * bulkhead. The gRPC error stays as the cause.
     *
     * <pre>{@code
     * VideoSummary video = GrpcClients.call(() -> videos.getVideoSummary(request));
     * }</pre>
     */
    public static <T> T call(Supplier<T> call) {
        try {
            return call.get();
        } catch (StatusRuntimeException e) {
            throw GrpcErrorMapper.toException(e);
        }
    }

    /** Stops the retry timer; the channels belong to whoever made them. */
    @Override
    public void close() {
        retries.shutdownNow();
    }

    /** sparta.engagement.v1.FriendService is served by engagement: the proto package names the service. */
    static String targetOf(String serviceName) {
        String[] parts = serviceName.split("\\.");
        if (parts.length < 4 || !parts[0].equals("sparta")) {
            throw new IllegalArgumentException(serviceName + " is not a SPARTA service (sparta.<service>.v1.<Name>)");
        }
        return parts[1];
    }

    private TargetGuard guard(String target) {
        return guards.computeIfAbsent(target, name -> {
            CallLimits defaults = policies.defaults();
            CallLimits.CircuitBreaker breaker = defaults.circuitBreaker();
            int inARow = breaker.openAfterConsecutiveFailures();
            // The last n calls all failed = n failures in a row.
            CircuitBreaker circuitBreaker = CircuitBreaker.of(caller + "->" + name, CircuitBreakerConfig.custom()
                    .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                    .slidingWindowSize(inARow)
                    .minimumNumberOfCalls(inARow)
                    .failureRateThreshold(100)
                    .waitDurationInOpenState(breaker.openFor())
                    .permittedNumberOfCallsInHalfOpenState(breaker.halfOpenTestCalls())
                    .build());
            Bulkhead bulkhead = Bulkhead.of(caller + "->" + name, BulkheadConfig.custom()
                    .maxConcurrentCalls(defaults.bulkhead().maxConcurrentCalls())
                    .maxWaitDuration(Duration.ZERO)
                    .build());
            Gauge.builder(BREAKER_STATE, circuitBreaker, GrpcClients::stateValue)
                    .description("The circuit breaker of a gRPC target: 0 closed, 1 open, 2 half-open")
                    .tag("caller", caller)
                    .tag("target", name)
                    .strongReference(true)
                    .register(meters);
            return new TargetGuard(name, circuitBreaker, bulkhead);
        });
    }

    private static double stateValue(CircuitBreaker breaker) {
        return switch (breaker.getState()) {
            case OPEN, FORCED_OPEN -> 1;
            case HALF_OPEN -> 2;
            default -> 0;
        };
    }

    private CallLimits limitsFor(MethodDescriptor<?, ?> method, CallOptions options) {
        if (caller.equals(GRAPHQL)) {
            GraphqlCall kind = options.getOption(GRAPHQL_CALL);
            if (kind == null) {
                throw new IllegalStateException("GraphQL's call of " + method.getFullMethodName()
                        + " needs its kind: stub.withOption(GrpcClients.GRAPHQL_CALL, GraphqlCall.QUERY)");
            }
            return policies.graphql(kind);
        }
        return policies.get(caller, method.getFullMethodName()).limits();
    }

    private static ServiceDescriptor serviceOf(Class<?> stubType, Class<?> grpc) {
        try {
            if (grpc != null && grpc.getMethod("getServiceDescriptor").invoke(null) instanceof ServiceDescriptor s) {
                return s;
            }
        } catch (ReflectiveOperationException e) {
            // not a generated stub: said below
        }
        throw new IllegalArgumentException(stubType.getName()
                + " is not a stub of a generated *Grpc class (FriendServiceGrpc.FriendServiceBlockingStub)");
    }

    private static <T> T newStub(Class<T> stubType, Class<?> grpc, Channel channel) {
        for (Method factory : grpc.getMethods()) {
            if (Modifier.isStatic(factory.getModifiers()) && factory.getReturnType().equals(stubType)
                    && factory.getParameterCount() == 1 && factory.getParameterTypes()[0].equals(Channel.class)) {
                try {
                    return stubType.cast(factory.invoke(null, channel));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("cannot make a " + stubType.getName(), e);
                }
            }
        }
        throw new IllegalArgumentException(grpc.getName() + " has no factory for " + stubType.getName());
    }

    /** The breaker and bulkhead of one target service. */
    record TargetGuard(String target, CircuitBreaker breaker, Bulkhead bulkhead) {
    }

    /** The channel a stub calls through: each call gets its policy and the target's guard. */
    private final class PolicyChannel extends Channel {

        private final Channel channel;
        private final TargetGuard guard;

        PolicyChannel(Channel channel, TargetGuard guard) {
            this.channel = channel;
            this.guard = guard;
        }

        @Override
        public <Q, R> ClientCall<Q, R> newCall(MethodDescriptor<Q, R> method, CallOptions options) {
            CallLimits limits = limitsFor(method, options);   // no policy: fails here, naming the method
            Deadline deadline = Deadline.after(limits.deadline().toNanos(), TimeUnit.NANOSECONDS);
            if (options.getDeadline() != null) {
                deadline = deadline.minimum(options.getDeadline());
            }
            Deadline incoming = Context.current().getDeadline();
            if (incoming != null) {
                deadline = deadline.minimum(incoming);
            }
            return new GuardedCall<>(caller, channel, method, options.withDeadline(deadline), limits, guard,
                    retries);
        }

        @Override
        public String authority() {
            return channel.authority();
        }
    }
}
