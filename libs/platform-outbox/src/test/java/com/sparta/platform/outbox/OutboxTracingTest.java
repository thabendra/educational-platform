package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

/** The trace that travels from the request to the listener (PLT-04 sub-problem 7, NFR-MA-01). */
class OutboxTracingTest {

    private static final Destination VIDEO_EVENTS = Destination.parse("topic:sparta-video-events");

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build())
            .build();

    @AfterEach
    void close() {
        sdk.close();
    }

    @Test
    void outsideATraceTheWriterSavesNoTraceparent() {
        assertThat(OutboxTracing.currentTraceparent()).isNull();
    }

    @Test
    void insideARequestTheWriterSavesItsTraceparent() {
        Span request = sdk.getTracer("test").spanBuilder("POST /videos").startSpan();
        try (var _ = request.makeCurrent()) {
            assertThat(OutboxTracing.currentTraceparent()).isEqualTo("00-" + request.getSpanContext().getTraceId()
                    + "-" + request.getSpanContext().getSpanId() + "-01");
        } finally {
            request.end();
        }
    }

    @Test
    void theRelaysPublishSpanIsAChildOfTheRequestAndTheMessageCarriesIt() {
        Span request = sdk.getTracer("test").spanBuilder("POST /videos").startSpan();
        String stored;
        try (var _ = request.makeCurrent()) {
            stored = OutboxTracing.currentTraceparent();
        }
        request.end();

        UUID eventId = UUID.randomUUID();
        Span publish = new OutboxTracing(sdk).startPublish(stored, VIDEO_EVENTS, eventId);
        String sent = OutboxTracing.traceparentOf(publish);
        publish.end();

        SpanData data = spans.getFinishedSpanItems().stream().filter(s -> s.getName().startsWith("publish"))
                .findFirst().orElseThrow();
        assertThat(data.getName()).isEqualTo("publish sparta-video-events");
        assertThat(data.getKind()).isEqualTo(SpanKind.PRODUCER);
        assertThat(data.getTraceId()).isEqualTo(request.getSpanContext().getTraceId());       // the same trace
        assertThat(data.getParentSpanId()).isEqualTo(request.getSpanContext().getSpanId());   // child of the request
        assertThat(data.getAttributes().asMap().toString())
                .contains("aws_sns").contains("sparta-video-events").contains(eventId.toString());
        // The listener continues from the publish span.
        assertThat(sent).isEqualTo("00-" + data.getTraceId() + "-" + data.getSpanId() + "-01");
    }

    @Test
    void aRowWithoutAValidTraceparentGetsNoSpan() {
        var tracing = new OutboxTracing(sdk);
        assertThat(tracing.startPublish(null, VIDEO_EVENTS, UUID.randomUUID())).isNull();
        assertThat(tracing.startPublish("not-a-traceparent", VIDEO_EVENTS, UUID.randomUUID())).isNull();
        assertThat(tracing.startPublish("00-00000000000000000000000000000000-0000000000000000-01", VIDEO_EVENTS,
                UUID.randomUUID())).isNull();
        assertThat(spans.getFinishedSpanItems()).isEmpty();
    }

    @Test
    void withoutTheJavaAgentTheStoredTraceparentIsPassedOnUnchanged() {
        String stored = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
        Span publish = new OutboxTracing(OpenTelemetry.noop()).startPublish(stored, VIDEO_EVENTS, UUID.randomUUID());
        assertThat(OutboxTracing.traceparentOf(publish)).isEqualTo(stored);
        publish.end();
    }
}
