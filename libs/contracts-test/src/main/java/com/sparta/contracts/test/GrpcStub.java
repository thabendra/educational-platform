package com.sparta.contracts.test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.ServiceDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

/**
 * A stand-in for another SPARTA service in tests (CON-02, A-30): a real gRPC server, in memory, for any service of
 * contracts/proto, built from its generated {@code *Grpc} class, that answers what the test programs.
 *
 * <pre>{@code
 * try (GrpcStub engagement = GrpcStub.of(FriendServiceGrpc.class)
 *         .failNext(FriendServiceGrpc.getAreFriendsMethod(), Status.Code.UNAVAILABLE, 5)
 *         .answer(FriendServiceGrpc.getAreFriendsMethod(), req -> AreFriendsResponse.newBuilder()
 *                 .setFriends(true).build())) {
 *     var friends = FriendServiceGrpc.newBlockingStub(engagement.channel());
 *     ...
 *     assertThat(engagement.calls(FriendServiceGrpc.getAreFriendsMethod())).hasSize(6);
 * }
 * }</pre>
 *
 * <p>Per method: one steady rule ({@code answer} or {@code fail}), the calls queued in front of it by
 * {@code failNext}, and a {@code delay} before either. A method with no rule answers UNIMPLEMENTED, saying so. A
 * {@link SpartaException}, given to {@code fail} or thrown by an answer, is sent exactly as a SPARTA server sends it
 * ({@link GrpcErrorMapper#toStatus}). Every call is recorded with its headers. A method is named by its descriptor
 * (typed: the compiler checks request and reply) or by its name ("AreFriends", checked when it is set).
 */
public final class GrpcStub implements AutoCloseable {

    /** One call the stub received: the full method name, the request and the caller's headers. */
    public record Call(String method, Object request, Metadata headers) {
    }

    private static final Context.Key<Metadata> HEADERS = Context.key("grpc-stub-headers");

    private final ServiceDescriptor service;
    private final Map<String, MethodDescriptor<?, ?>> methodsByName = new LinkedHashMap<>();
    private final Map<String, Script> scripts = new ConcurrentHashMap<>();
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final String target = InProcessServerBuilder.generateName();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "grpc-stub-delay");
        thread.setDaemon(true);
        return thread;
    });
    private final Server server;
    private final ManagedChannel channel;

    private GrpcStub(ServiceDescriptor service) {
        this.service = service;
        ServerServiceDefinition.Builder definition = ServerServiceDefinition.builder(service);
        for (MethodDescriptor<?, ?> method : service.getMethods()) {
            methodsByName.put(method.getBareMethodName(), method);
            add(definition, method);
        }
        ServerInterceptor recordHeaders = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                               ServerCallHandler<Q, R> next) {
                return Contexts.interceptCall(Context.current().withValue(HEADERS, headers), call, headers, next);
            }
        };
        try {
            this.server = InProcessServerBuilder.forName(target)
                    .addService(ServerInterceptors.intercept(definition.build(), recordHeaders))
                    .build()
                    .start();
        } catch (IOException e) {
            throw new IllegalStateException("GrpcStub: cannot start the in-process server for " + service.getName(), e);
        }
        this.channel = InProcessChannelBuilder.forName(target).build();
    }

    /**
     * A running stub of the service of a generated class ({@code FriendServiceGrpc.class}). Every method answers
     * UNIMPLEMENTED until the test programs it.
     */
    public static GrpcStub of(Class<?> serviceGrpc) {
        Object descriptor;
        try {
            descriptor = serviceGrpc.getMethod("getServiceDescriptor").invoke(null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalArgumentException("GrpcStub: " + serviceGrpc.getName()
                    + " is not a generated *Grpc class (it has no static getServiceDescriptor())", e);
        }
        if (!(descriptor instanceof ServiceDescriptor service)) {
            throw new IllegalArgumentException("GrpcStub: " + serviceGrpc.getName() + " is not a generated *Grpc class");
        }
        return new GrpcStub(service);
    }

    /** Answers every call of the method with {@code answer}'s reply (it may throw a SpartaException). */
    public <Q, R> GrpcStub answer(MethodDescriptor<Q, R> method, Function<? super Q, ? extends R> answer) {
        script(own(method)).steady = request -> answer.apply(cast(request));
        return this;
    }

    /** As {@link #answer(MethodDescriptor, Function)}, by the method's name; the reply's type is checked per call. */
    public GrpcStub answer(String method, Function<Object, Object> answer) {
        script(named(method)).steady = answer::apply;
        return this;
    }

    /** Fails every call of the method with this status. */
    public GrpcStub fail(MethodDescriptor<?, ?> method, Status.Code code) {
        script(own(method)).steady = failing(code);
        return this;
    }

    /** Fails every call of the method with this status, by the method's name. */
    public GrpcStub fail(String method, Status.Code code) {
        script(named(method)).steady = failing(code);
        return this;
    }

    /** Fails every call of the method with this SPARTA error, as a SPARTA server sends it. */
    public GrpcStub fail(MethodDescriptor<?, ?> method, SpartaException error) {
        script(own(method)).steady = failing(error);
        return this;
    }

    /** Fails every call of the method with this SPARTA error, by the method's name. */
    public GrpcStub fail(String method, SpartaException error) {
        script(named(method)).steady = failing(error);
        return this;
    }

    /** Fails the next {@code times} calls of the method with this status, then goes back to its steady rule. */
    public GrpcStub failNext(MethodDescriptor<?, ?> method, Status.Code code, int times) {
        return queue(own(method), code, times);
    }

    /** As {@link #failNext(MethodDescriptor, Status.Code, int)}, by the method's name. */
    public GrpcStub failNext(String method, Status.Code code, int times) {
        return queue(named(method), code, times);
    }

    /** Waits this long before each answer or failure of the method; a caller that gives up first gets nothing. */
    public GrpcStub delay(MethodDescriptor<?, ?> method, Duration delay) {
        return delayed(own(method), delay);
    }

    /** As {@link #delay(MethodDescriptor, Duration)}, by the method's name. */
    public GrpcStub delay(String method, Duration delay) {
        return delayed(named(method), delay);
    }

    /** A channel to the stub, for a generated client ({@code FriendServiceGrpc.newBlockingStub(stub.channel())}). */
    public ManagedChannel channel() {
        return channel;
    }

    /** The in-process name of the stub, for a channel built elsewhere ({@code InProcessChannelBuilder.forName}). */
    public String target() {
        return target;
    }

    /** Every call received, in order. */
    public List<Call> calls() {
        return List.copyOf(calls);
    }

    /** The calls of one method, in order. */
    public List<Call> calls(MethodDescriptor<?, ?> method) {
        return calls(own(method).getFullMethodName());
    }

    /** The calls of one method, by its name, in order. */
    public List<Call> calls(String method) {
        String fullName = method.contains("/") ? method : named(method).getFullMethodName();
        return calls.stream().filter(call -> call.method().equals(fullName)).toList();
    }

    /** The requests of one method, typed, in order. */
    public <Q> List<Q> requests(MethodDescriptor<Q, ?> method) {
        return calls(method).stream().map(call -> GrpcStub.<Q>cast(call.request())).toList();
    }

    /** Stops the server, the channel and the delays. */
    @Override
    public void close() {
        channel.shutdownNow();
        server.shutdownNow();
        scheduler.shutdownNow();
        try {
            channel.awaitTermination(5, TimeUnit.SECONDS);
            server.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private <Q, R> void add(ServerServiceDefinition.Builder definition, MethodDescriptor<Q, R> method) {
        definition.addMethod(method, ServerCalls.asyncUnaryCall((request, reply) -> handle(method, request, reply)));
    }

    private <Q, R> void handle(MethodDescriptor<Q, R> method, Q request, StreamObserver<R> reply) {
        String name = method.getFullMethodName();
        calls.add(new Call(name, request, HEADERS.get()));
        Script script = script(method);
        Action action = script.next();
        Runnable respond = () -> respond(method, action, request, reply);
        Duration delay = script.delay;
        if (delay.isZero()) {
            respond.run();
        } else {
            scheduler.schedule(respond, delay.toNanos(), TimeUnit.NANOSECONDS);
        }
    }

    private <Q, R> void respond(MethodDescriptor<Q, R> method, Action action, Q request, StreamObserver<R> reply) {
        String name = method.getFullMethodName();
        if (reply instanceof ServerCallStreamObserver<R> call && call.isCancelled()) {
            return;   // the caller gave up (its deadline passed): nobody to answer
        }
        if (action == null) {
            reply.onError(Status.UNIMPLEMENTED.withDescription("GrpcStub: no answer for " + name
                    + "; call answer(...) or fail(...)").asRuntimeException());
            return;
        }
        Object answer;
        try {
            answer = action.apply(request);
        } catch (SpartaException e) {
            reply.onError(GrpcErrorMapper.toStatus(e));
            return;
        } catch (StatusRuntimeException e) {
            reply.onError(e);
            return;
        } catch (RuntimeException e) {
            reply.onError(Status.INTERNAL.withDescription("GrpcStub: the answer for " + name + " threw " + e)
                    .withCause(e).asRuntimeException());
            return;
        }
        Class<?> expected = replyType(method);
        if (answer == null || (expected != null && !expected.isInstance(answer))) {
            reply.onError(Status.INTERNAL.withDescription("GrpcStub: the answer for " + name + " is "
                    + (answer == null ? "null" : answer.getClass().getName()) + ", not a "
                    + (expected == null ? "reply" : expected.getName())).asRuntimeException());
            return;
        }
        try {
            reply.onNext(GrpcStub.<R>cast(answer));
            reply.onCompleted();
        } catch (StatusRuntimeException | IllegalStateException e) {
            // cancelled between the check and the answer: nobody to answer
        }
    }

    private static Class<?> replyType(MethodDescriptor<?, ?> method) {
        if (method.getResponseMarshaller() instanceof MethodDescriptor.PrototypeMarshaller<?> marshaller
                && marshaller.getMessagePrototype() != null) {
            return marshaller.getMessagePrototype().getClass();
        }
        return null;
    }

    private GrpcStub queue(MethodDescriptor<?, ?> method, Status.Code code, int times) {
        if (times < 1) {
            throw new IllegalArgumentException("GrpcStub: failNext needs times >= 1, not " + times);
        }
        Action fail = failing(code);
        Script script = script(method);
        synchronized (script) {
            for (int i = 0; i < times; i++) {
                script.queued.add(fail);
            }
        }
        return this;
    }

    private GrpcStub delayed(MethodDescriptor<?, ?> method, Duration delay) {
        if (delay.isNegative()) {
            throw new IllegalArgumentException("GrpcStub: a delay can't be negative: " + delay);
        }
        script(method).delay = delay;
        return this;
    }

    private static Action failing(Status.Code code) {
        if (code == Status.Code.OK) {
            throw new IllegalArgumentException("GrpcStub: OK is not a failure; use answer(...)");
        }
        return request -> {
            throw code.toStatus().withDescription("GrpcStub: fail").asRuntimeException();
        };
    }

    private static Action failing(SpartaException error) {
        return request -> {
            throw error;   // sent like a thrown one: GrpcErrorMapper.toStatus, per call
        };
    }

    private Script script(MethodDescriptor<?, ?> method) {
        return scripts.computeIfAbsent(method.getFullMethodName(), name -> new Script());
    }

    private MethodDescriptor<?, ?> own(MethodDescriptor<?, ?> method) {
        if (methodsByName.get(method.getBareMethodName()) == null
                || !service.getName().equals(method.getServiceName())) {
            throw new IllegalArgumentException("GrpcStub: " + method.getFullMethodName() + " is not a method of "
                    + service.getName());
        }
        return method;
    }

    private MethodDescriptor<?, ?> named(String name) {
        MethodDescriptor<?, ?> method = methodsByName.get(name);
        if (method == null) {
            throw new IllegalArgumentException("GrpcStub: " + service.getName() + " has no method " + name
                    + " (has: " + String.join(", ", methodsByName.keySet()) + ")");
        }
        return method;
    }

    @SuppressWarnings("unchecked")   // the request and reply types are the method's own, set by the generated code
    private static <T> T cast(Object value) {
        return (T) value;
    }

    /** What a call of a method gets: a reply, or an exception (StatusRuntimeException, SpartaException). */
    @FunctionalInterface
    private interface Action {
        Object apply(Object request);
    }

    /** The rules of one method. */
    private static final class Script {
        volatile Action steady;
        volatile Duration delay = Duration.ZERO;
        final Deque<Action> queued = new ArrayDeque<>();

        synchronized Action next() {
            Action first = queued.poll();
            return first != null ? first : steady;
        }
    }
}
