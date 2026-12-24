package com.sparta.platform.listener;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.slf4j.MDC;

import com.sparta.contracts.events.Envelope;
import com.sparta.platform.web.RequestIds;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;

/**
 * One trace and one log context per handled message (PLT-05 main flow step 2, AC-12, NFR-MA-01, A-24):
 * <ul>
 *   <li>the log context gets the Envelope's {@code requestId} and the message's {@code eventId}, so every log line of
 *       the handler (and of its after-commit work) names them; the previous values come back afterwards;</li>
 *   <li>a CONSUMER span {@code process <queue>} continues the trace of the message's {@code traceparent} attribute
 *       (PLT-04's publish span), so one trace runs from the request to the handler. An event older than
 *       shared.observability.trace-link-after-sec (a retry hours later, a backlog) starts a new trace with a link to
 *       the old one instead (PLT-08). A failure marks the span ERROR.</li>
 * </ul>
 * The OpenTelemetry Java agent (PLT-08) fills the OpenTelemetry API; without it there are no spans, only the log
 * context.
 */
final class ListenerTracing {

    /** Log context (MDC) key of the event being handled; same name in stdout JSON and OTLP records (PLT-08). */
    static final String EVENT_ID = "event_id";

    /** No spans, log context only. */
    static final ListenerTracing NONE = new ListenerTracing(OpenTelemetry.noop(), Duration.ofSeconds(300));

    private static final TextMapGetter<Map<String, String>> ATTRIBUTES = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };

    private final Tracer tracer;
    private final Duration linkAfter;

    /** @param linkAfter shared.observability.trace-link-after-sec */
    ListenerTracing(OpenTelemetry openTelemetry, Duration linkAfter) {
        this.tracer = openTelemetry.getTracer("com.sparta.platform.listener");
        this.linkAfter = linkAfter;
    }

    /** Opens the log context and the span of one message; close it when the handling ends. */
    Handling open(String queue, Map<String, String> attributes, Envelope<?> envelope, UUID eventId) {
        String previousRequestId = MDC.get(RequestIds.MDC_KEY);
        String previousEventId = MDC.get(EVENT_ID);
        MDC.put(EVENT_ID, eventId.toString());
        if (envelope != null && envelope.requestId() != null) {
            MDC.put(RequestIds.MDC_KEY, envelope.requestId().toString());
        } else {
            MDC.remove(RequestIds.MDC_KEY);
        }

        SpanContext sent = Span.fromContext(W3CTraceContextPropagator.getInstance()
                .extract(Context.root(), attributes, ATTRIBUTES)).getSpanContext();
        var span = tracer.spanBuilder("process " + queue)
                .setSpanKind(SpanKind.CONSUMER)
                .setAttribute("messaging.system", "aws_sqs")
                .setAttribute("messaging.operation", "process")
                .setAttribute("messaging.destination.name", queue)
                .setAttribute("messaging.message.id", eventId.toString());
        if (!sent.isValid()) {
            span.setNoParent();
        } else if (envelope != null && envelope.occurredAt() != null
                && Duration.between(envelope.occurredAt(), Instant.now()).compareTo(linkAfter) > 0) {
            span.setNoParent().addLink(sent);                    // old: a new trace that points to the request's
        } else {
            span.setParent(Context.root().with(Span.wrap(sent)));
        }
        Span started = span.startSpan();
        return new Handling(started, started.makeCurrent(), previousRequestId, previousEventId);
    }

    /** The open log context and span of one message. */
    static final class Handling implements AutoCloseable {
        private final Span span;
        private final io.opentelemetry.context.Scope scope;
        private final String previousRequestId;
        private final String previousEventId;

        private Handling(Span span, io.opentelemetry.context.Scope scope, String previousRequestId,
                String previousEventId) {
            this.span = span;
            this.scope = scope;
            this.previousRequestId = previousRequestId;
            this.previousEventId = previousEventId;
        }

        void failed(Throwable e) {
            span.setStatus(StatusCode.ERROR, MessageHandling.error(e));
        }

        @Override
        public void close() {
            scope.close();
            span.end();
            restore(RequestIds.MDC_KEY, previousRequestId);
            restore(EVENT_ID, previousEventId);
        }

        private static void restore(String key, String value) {
            if (value == null) {
                MDC.remove(key);
            } else {
                MDC.put(key, value);
            }
        }
    }
}
