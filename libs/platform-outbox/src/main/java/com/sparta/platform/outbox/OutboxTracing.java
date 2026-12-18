package com.sparta.platform.outbox;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;

/**
 * One trace from the request to the listener (PLT-04, NFR-MA-01, A-24): the writer saves the request's W3C
 * {@code traceparent} in the row; the relay continues that trace with a short "publish" span per row and sends the
 * span's traceparent as a message attribute, which the listener continues (PLT-05).
 *
 * <p>The trace comes from the OpenTelemetry API, which the OpenTelemetry Java agent (PLT-08) fills. Without the agent
 * there is no trace: the writer saves no traceparent, and a stored one is passed on unchanged.
 */
final class OutboxTracing {

    private static final TextMapPropagator W3C = W3CTraceContextPropagator.getInstance();
    private static final String TRACEPARENT = "traceparent";

    private static final TextMapGetter<Map<String, String>> FROM_MAP = new TextMapGetter<>() {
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

    OutboxTracing(OpenTelemetry openTelemetry) {
        this.tracer = openTelemetry.getTracer("com.sparta.platform.outbox");
    }

    /** The traceparent of the current trace (the request writing the event), or null when there is none. */
    static String currentTraceparent() {
        return traceparentOf(Context.current());
    }

    /**
     * Starts the relay's publish span, a child of the stored trace; the caller ends it. Null when the row has no
     * valid traceparent (written outside a trace): such rows are sent without one.
     */
    Span startPublish(String traceparent, Destination destination, UUID eventId) {
        if (traceparent == null) {
            return null;
        }
        Context parent = W3C.extract(Context.root(), Map.of(TRACEPARENT, traceparent), FROM_MAP);
        if (!Span.fromContext(parent).getSpanContext().isValid()) {
            return null;
        }
        return tracer.spanBuilder("publish " + destination.name())
                .setParent(parent)
                .setSpanKind(SpanKind.PRODUCER)
                .setAttribute("messaging.system", destination.kind() == Destination.Kind.TOPIC ? "aws_sns" : "aws_sqs")
                .setAttribute("messaging.destination.name", destination.name())
                .setAttribute("messaging.message.id", eventId.toString())
                .startSpan();
    }

    /** The traceparent that makes the listener a child of {@code span}. */
    static String traceparentOf(Span span) {
        return traceparentOf(Context.root().with(span));
    }

    private static String traceparentOf(Context context) {
        Map<String, String> carrier = new HashMap<>();
        W3C.inject(context, carrier, Map::put);
        return carrier.get(TRACEPARENT);
    }
}
