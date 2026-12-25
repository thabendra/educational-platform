package com.sparta.platform.grpc.client;

import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.grpc.client.GrpcClients.TargetGuard;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Deadline;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One unary call made with its policy (CON-02): bulkhead, breaker, deadline, and new attempts while it fails with a
 * retried code. Every method of contracts/proto is unary, so the one request can be sent again. The caller sees one
 * call: the headers, reply and status of the attempt that ended it. A call that ends in an error is logged once,
 * {@code grpc.call_failed} (WARN), with what identifies it and never the request or reply.
 */
final class GuardedCall<Q, R> extends ClientCall<Q, R> {

    static final Metadata.Key<String> REQUEST_ID = Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER);
    private static final Logger log = LoggerFactory.getLogger(GuardedCall.class);

    private final String caller;
    private final long created = System.nanoTime();
    private final Channel channel;
    private final MethodDescriptor<Q, R> method;
    private final CallOptions options;
    private final CallLimits limits;
    private final TargetGuard guard;
    private final ScheduledExecutorService retries;
    private final Executor callbacks;

    // Guarded by this.
    private Listener<R> listener;
    private Metadata headers;
    private Q request;
    private int attempts;
    private ClientCall<Q, R> current;
    private ScheduledFuture<?> pendingRetry;
    private boolean holdsBulkhead;
    private boolean finished;

    GuardedCall(String caller, Channel channel, MethodDescriptor<Q, R> method, CallOptions options, CallLimits limits,
                TargetGuard guard, ScheduledExecutorService retries) {
        this.caller = caller;
        this.channel = channel;
        this.method = method;
        this.options = options;
        this.limits = limits;
        this.guard = guard;
        this.retries = retries;
        Executor executor = options.getExecutor();
        this.callbacks = executor != null ? executor : Runnable::run;
    }

    @Override
    public synchronized void start(Listener<R> responseListener, Metadata requestHeaders) {
        this.listener = responseListener;
        this.headers = requestHeaders;
    }

    @Override
    public void request(int numMessages) {
        // one reply per attempt is asked for when the attempt starts
    }

    @Override
    public synchronized void sendMessage(Q message) {
        if (request != null) {
            throw new IllegalStateException(method.getFullMethodName() + " is unary: one request per call");
        }
        request = message;
    }

    @Override
    public void halfClose() {
        synchronized (this) {
            if (finished) {
                return;
            }
            if (!guard.bulkhead().tryAcquirePermission()) {
                finish(Status.UNAVAILABLE.withDescription("bulkhead of " + guard.target() + " is full ("
                        + limits.bulkhead().maxConcurrentCalls() + " calls at once): refused without a call"),
                        new Metadata(), null, null);
                return;
            }
            holdsBulkhead = true;
        }
        attempt();
    }

    @Override
    public synchronized void cancel(String message, Throwable cause) {
        if (finished) {
            return;
        }
        if (pendingRetry != null) {
            pendingRetry.cancel(false);
        }
        if (current != null) {
            current.cancel(message, cause);   // its close reports CANCELLED and ends this call
        } else {
            finish(Status.CANCELLED.withDescription(message).withCause(cause), new Metadata(), null, null);
        }
    }

    private void attempt() {
        ClientCall<Q, R> call;
        Metadata attemptHeaders = new Metadata();
        synchronized (this) {
            if (finished) {
                return;
            }
            Deadline deadline = options.getDeadline();
            if (deadline != null && deadline.isExpired()) {
                finish(Status.DEADLINE_EXCEEDED.withDescription("deadline passed before attempt " + (attempts + 1)),
                        new Metadata(), null, null);
                return;
            }
            if (!guard.breaker().tryAcquirePermission()) {
                finish(Status.UNAVAILABLE.withDescription("circuit breaker of " + guard.target()
                        + " is open: refused without a call"), new Metadata(), null, null);
                return;
            }
            attempts++;
            attemptHeaders.merge(headers);
            call = channel.newCall(method, options);
            current = call;
        }
        long started = System.nanoTime();
        call.start(new Attempt(started), attemptHeaders);
        call.request(2);   // a second reply would be an error the transport reports
        call.sendMessage(request);
        call.halfClose();
    }

    /** One attempt's answer: kept until it is known whether the call ends with it. */
    private final class Attempt extends Listener<R> {

        private final long started;
        private Metadata replyHeaders;
        private R reply;

        Attempt(long started) {
            this.started = started;
        }

        @Override
        public void onHeaders(Metadata replyHeaders) {
            this.replyHeaders = replyHeaders;
        }

        @Override
        public void onMessage(R message) {
            this.reply = message;
        }

        @Override
        public void onClose(Status status, Metadata trailers) {
            long took = System.nanoTime() - started;
            if (limits.circuitBreaker().countAs().contains(status.getCode())) {
                guard.breaker().onError(took, TimeUnit.NANOSECONDS, status.asRuntimeException());
            } else if (status.getCode() == Status.Code.CANCELLED) {
                guard.breaker().releasePermission();   // the caller gave up: says nothing about the target
            } else {
                guard.breaker().onSuccess(took, TimeUnit.NANOSECONDS);   // an answer, a business error included
            }
            synchronized (GuardedCall.this) {
                long backoff = backoff();
                if (!finished && retried(status) && attempts < limits.retry().maxAttempts() && fits(backoff)) {
                    current = null;
                    pendingRetry = retries.schedule(GuardedCall.this::attempt, backoff, TimeUnit.NANOSECONDS);
                    return;
                }
                finish(status, trailers, replyHeaders, reply);
            }
        }
    }

    private boolean retried(Status status) {
        return limits.retry().onlyFor().contains(status.getCode());
    }

    /** The wait before the next attempt: the backoff, with jitter between half and one and a half of it. */
    private long backoff() {
        long backoff = limits.retry().backoff().toNanos();
        if (limits.retry().jitter() && backoff > 0) {
            backoff = backoff / 2 + ThreadLocalRandom.current().nextLong(backoff + 1);
        }
        return backoff;
    }

    /** Whether the next attempt still starts before the deadline. */
    private boolean fits(long backoff) {
        Deadline deadline = options.getDeadline();
        return deadline == null || deadline.timeRemaining(TimeUnit.NANOSECONDS) > backoff;
    }

    /** Ends the call once: frees the bulkhead and tells the caller, on the caller's executor. Holds this. */
    private void finish(Status status, Metadata trailers, Metadata replyHeaders, R reply) {
        if (finished) {
            return;
        }
        finished = true;
        if (holdsBulkhead) {
            guard.bulkhead().onComplete();
            holdsBulkhead = false;
        }
        if (!status.isOk()) {
            logFailure(status, trailers);
        }
        Listener<R> to = listener;
        callbacks.execute(() -> {
            if (replyHeaders != null) {
                to.onHeaders(replyHeaders);
            }
            if (reply != null && status.isOk()) {
                to.onMessage(reply);
            }
            to.onClose(status, trailers);
        });
    }

    private void logFailure(Status status, Metadata trailers) {
        String errorCode = GrpcErrorMapper.toException(status.asRuntimeException(trailers)).code().name();
        log.atWarn()
                .addKeyValue("event", "grpc.call_failed")
                .addKeyValue("caller", caller)
                .addKeyValue("target", guard.target())
                .addKeyValue("method", method.getFullMethodName())
                .addKeyValue("status", status.getCode().name())
                .addKeyValue("errorCode", errorCode)
                .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - created))
                .addKeyValue("attempts", attempts)
                .addKeyValue("requestId", headers == null ? null : headers.get(REQUEST_ID))
                .log("grpc.call_failed");
    }
}
