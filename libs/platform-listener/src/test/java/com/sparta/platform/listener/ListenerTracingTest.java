package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.contracts.events.VideoPublished;
import com.sparta.contracts.test.EventExamples;
import com.sparta.platform.web.RequestIds;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The request's trace and requestId follow the message into the handler (PLT-05 sub-problem 8, AC-12): a real
 * OpenTelemetry SDK keeps the spans in memory; the handlers record the log context they see. No database: the
 * handlers have dedupe = false.
 */
class ListenerTracingTest {

    private static final String QUEUE = "sparta-chat--video-events";
    private static final Logger HANDLER_LOG = LoggerFactory.getLogger("chat.handler");

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build())
            .build();

    /** What a handler saw: the log context and the current span, inside the handler and after its commit. */
    record Seen(Map<String, String> mdc, String traceId, String spanId, String where) {
    }

    static final List<Seen> SEEN = new CopyOnWriteArrayList<>();

    static Seen seen(String where) {
        var context = Span.current().getSpanContext();
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        return new Seen(mdc == null ? Map.of() : new HashMap<>(mdc), context.getTraceId(), context.getSpanId(), where);
    }

    static class Handlers {
        @SpartaListener(queue = QUEUE, type = EventTypes.Names.VIDEO_PUBLISHED, dedupe = false)
        void onPublished(Envelope<VideoPublished> event) {
            HANDLER_LOG.info("creating the chat entry");
            SEEN.add(seen("handler"));
            AfterCommit.run(() -> SEEN.add(seen("after-commit")));
        }

        @SpartaListener(queue = QUEUE, type = EventTypes.Names.VIDEO_DELETED, dedupe = false)
        void onDeleted(Envelope<VideoDeleted> event) {
            throw new IllegalStateException("a bug");
        }

        @SpartaListener(queue = "sparta-results", type = "video.processed", dedupe = false)
        void onResult(JsonNode result) {
            SEEN.add(seen("result"));
        }
    }

    private ListenerDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        SEEN.clear();
        MDC.clear();
        var registry = new ListenerRegistry();
        registry.register(new Handlers());
        var runner = new HandlerRunner(new MessageHandlingTest.NoDatabase(), null, Duration.ofSeconds(45));
        dispatcher = new ListenerDispatcher(registry, runner, JsonMapper.builder().build(),
                new ListenerTracing(sdk, Duration.ofSeconds(300)));
    }

    @AfterEach
    void tearDown() {
        sdk.close();
        MDC.clear();
    }

    /** The request on the sending side: a span T and its traceparent, as PLT-04's publish span sends it. */
    private Span request() {
        Span request = sdk.getTracer("video").spanBuilder("publish sparta-video-events").startSpan();
        request.end();
        return request;
    }

    private static String traceparent(Span span) {
        return "00-" + span.getSpanContext().getTraceId() + "-" + span.getSpanContext().getSpanId() + "-01";
    }

    /** The example of {@code type} in events.yaml, with this test's eventId, requestId and time. */
    private static String envelope(UUID eventId, String type, UUID requestId, Instant occurredAt) {
        return ListenerDispatcherTest.example(EventExamples.of(type), eventId, message -> {
            message.put("occurredAt", occurredAt.toString());
            if (requestId == null) {
                message.putNull("requestId");
            } else {
                message.put("requestId", requestId.toString());
            }
        });
    }

    private SpanData processSpan() {
        return spans.getFinishedSpanItems().stream().filter(s -> s.getName().startsWith("process "))
                .findFirst().orElseThrow();
    }

    @Test
    void theHandlersLogsCarryTheRequestIdAndItsSpanIsAChildOfTheSendersSpan() {              // AC-12
        Span sender = request();
        UUID eventId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        var attributes = Map.of("type", "video.published", "eventId", eventId.toString(),
                "traceparent", traceparent(sender));

        dispatcher.dispatch(QUEUE, attributes, envelope(eventId, "video.published", requestId, Instant.now()));

        SpanData process = processSpan();
        assertThat(process.getName()).isEqualTo("process " + QUEUE);
        assertThat(process.getKind()).isEqualTo(SpanKind.CONSUMER);
        assertThat(process.getTraceId()).isEqualTo(sender.getSpanContext().getTraceId());
        assertThat(process.getParentSpanId()).isEqualTo(sender.getSpanContext().getSpanId());
        assertThat(process.getAttributes().asMap().toString()).contains(eventId.toString()).contains("aws_sqs");

        // Inside the handler and in its after-commit work: the request's ids and the process span.
        assertThat(SEEN).extracting(Seen::where).containsExactly("handler", "after-commit");
        assertThat(SEEN).allSatisfy(seen -> {
            assertThat(seen.mdc()).containsEntry(RequestIds.MDC_KEY, requestId.toString())
                    .containsEntry(ListenerTracing.EVENT_ID, eventId.toString());
            assertThat(seen.spanId()).isEqualTo(process.getSpanId());
        });
    }

    @Test
    void anOldEventStartsANewTraceWithALinkToTheRequest() {
        Span sender = request();
        UUID eventId = UUID.randomUUID();
        var attributes = Map.of("type", "video.published", "eventId", eventId.toString(),
                "traceparent", traceparent(sender));

        dispatcher.dispatch(QUEUE, attributes,
                envelope(eventId, "video.published", null, Instant.now().minus(Duration.ofMinutes(10))));

        SpanData process = processSpan();
        assertThat(process.getTraceId()).isNotEqualTo(sender.getSpanContext().getTraceId());
        assertThat(process.getParentSpanContext().isValid()).isFalse();
        assertThat(process.getLinks()).singleElement().satisfies(link ->
                assertThat(link.getSpanContext().getSpanId()).isEqualTo(sender.getSpanContext().getSpanId()));
    }

    @Test
    void aFailureMarksTheSpanErrorAndTheLogContextIsRestored() {
        MDC.put(RequestIds.MDC_KEY, "the-poller's-own");
        UUID eventId = UUID.randomUUID();
        assertThatThrownBy(() -> dispatcher.dispatch(QUEUE,
                Map.of("type", "video.deleted", "eventId", eventId.toString()),
                envelope(eventId, "video.deleted", UUID.randomUUID(), Instant.now())))
                .isInstanceOf(IllegalStateException.class);

        assertThat(processSpan().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(processSpan().getStatus().getDescription()).contains("a bug");
        assertThat(MDC.get(RequestIds.MDC_KEY)).isEqualTo("the-poller's-own");
        assertThat(MDC.get(ListenerTracing.EVENT_ID)).isNull();
    }

    @Test
    void withoutATraceparentTheHandlerStartsItsOwnTrace() {
        UUID eventId = UUID.randomUUID();
        dispatcher.dispatch(QUEUE, Map.of("type", "video.published", "eventId", eventId.toString()),
                envelope(eventId, "video.published", null, Instant.now()));
        assertThat(processSpan().getParentSpanContext().isValid()).isFalse();
        assertThat(SEEN.getFirst().mdc()).containsEntry(ListenerTracing.EVENT_ID, eventId.toString())
                .doesNotContainKey(RequestIds.MDC_KEY);
    }

    @Test
    void aResultMessageWithoutAnEnvelopeContinuesTheTraceToo() {
        Span sender = request();
        UUID eventId = UUID.randomUUID();
        dispatcher.dispatch("sparta-results", Map.of("type", "video.processed", "eventId", eventId.toString(),
                "traceparent", traceparent(sender)), "{\"status\":\"READY\"}");
        assertThat(processSpan().getParentSpanId()).isEqualTo(sender.getSpanContext().getSpanId());
        assertThat(SEEN.getFirst().mdc()).containsEntry(ListenerTracing.EVENT_ID, eventId.toString());
    }
}
