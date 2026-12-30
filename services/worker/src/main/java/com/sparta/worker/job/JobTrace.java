package com.sparta.worker.job;

import java.util.HashMap;
import java.util.Map;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;

/**
 * One trace from Video's upload to Video's result handler (WRK-06, D98, PLT-04): a job runs in a CONSUMER span
 * {@code process sparta-jobs}, the child of the job message's W3C {@code traceparent} attribute (Video's outbox sends
 * it), and the result carries that span's traceparent ({@link #currentTraceparent}). The S3 and SQS calls of the job,
 * which the OpenTelemetry Java agent traces, sit inside the span.
 *
 * <p>The trace comes from the OpenTelemetry API, which the agent (PLT-08) fills. Without the agent there is no span of
 * the Worker: the job message's traceparent is passed on unchanged, and a job sent without one gives a result
 * without one.
 */
final class JobTrace {

    static final String TRACEPARENT = "traceparent";
    static final JobTrace NONE = new JobTrace(OpenTelemetry.noop());

    private static final TextMapPropagator W3C = W3CTraceContextPropagator.getInstance();
    private static final TextMapGetter<Map<String, MessageAttributeValue>> FROM_MESSAGE = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, MessageAttributeValue> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, MessageAttributeValue> carrier, String key) {
            MessageAttributeValue value = carrier == null ? null : carrier.get(key);
            return value == null ? null : value.stringValue();
        }
    };

    private final Tracer tracer;

    JobTrace(OpenTelemetry openTelemetry) {
        this.tracer = openTelemetry.getTracer("com.sparta.worker");
    }

    /** Starts the job's span and makes it current; close it when the job's handling ends. */
    Handling open(Message message, String queue) {
        SpanContext sent = Span.fromContext(W3C.extract(Context.root(), message.messageAttributes(), FROM_MESSAGE))
                .getSpanContext();
        var span = tracer.spanBuilder("process " + queue)
                .setSpanKind(SpanKind.CONSUMER)
                .setAttribute("messaging.system", "aws_sqs")
                .setAttribute("messaging.operation", "process")
                .setAttribute("messaging.destination.name", queue)
                .setAttribute("messaging.message.id", message.messageId());
        if (sent.isValid()) {
            span.setParent(Context.root().with(Span.wrap(sent)));
        } else {
            span.setNoParent();                                  // sent outside a trace: a trace of its own
        }
        Span started = span.startSpan();
        return new Handling(started, started.makeCurrent());
    }

    /** The traceparent of the current span (the job's), or null when there is none. */
    static String currentTraceparent() {
        Map<String, String> carrier = new HashMap<>();
        W3C.inject(Context.current(), carrier, Map::put);
        return carrier.get(TRACEPARENT);
    }

    /** The open span of one job. */
    static final class Handling implements AutoCloseable {

        private final Span span;
        private final Scope scope;

        private Handling(Span span, Scope scope) {
            this.span = span;
            this.scope = scope;
        }

        /** The try failed: the span says so, with the error's kind only (never its message, which may hold data). */
        void failed(Throwable e) {
            span.setStatus(StatusCode.ERROR, e.getClass().getName());
        }

        @Override
        public void close() {
            scope.close();
            span.end();
        }
    }
}
