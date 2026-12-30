package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;

/** The job's span (D98): the child of the message's traceparent, current while the job runs, its result's parent. */
class JobTraceTest {

    @RegisterExtension
    static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

    static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    static final String VIDEOS_SPAN = "00f067aa0ba902b7";

    final JobTrace trace = new JobTrace(OTEL.getOpenTelemetry());

    static Message message(String traceparent) {
        Message.Builder message = Message.builder().messageId("m-1").body("{}");
        if (traceparent != null) {
            message.messageAttributes(Map.of("traceparent",
                    MessageAttributeValue.builder().dataType("String").stringValue(traceparent).build()));
        }
        return message.build();
    }

    static SpanData onlySpan() {
        assertThat(OTEL.getSpans()).hasSize(1);
        return OTEL.getSpans().getFirst();
    }

    @Test
    void theJobContinuesVideosTrace() {
        String inside;
        try (JobTrace.Handling _ = trace.open(message("00-" + TRACE_ID + "-" + VIDEOS_SPAN + "-01"),
                "sparta-jobs")) {
            inside = JobTrace.currentTraceparent();
        }

        SpanData span = onlySpan();
        assertThat(span.getName()).isEqualTo("process sparta-jobs");
        assertThat(span.getKind()).isEqualTo(SpanKind.CONSUMER);
        assertThat(span.getTraceId()).isEqualTo(TRACE_ID);
        assertThat(span.getParentSpanId()).isEqualTo(VIDEOS_SPAN);
        assertThat(span.getAttributes().asMap()).containsValues("aws_sqs", "process", "sparta-jobs", "m-1");
        assertThat(inside).as("the result's traceparent").isEqualTo("00-" + TRACE_ID + "-" + span.getSpanId() + "-01");
    }

    @Test
    void aJobSentWithoutATraceStartsItsOwn() {
        for (String traceparent : new String[] {null, "not-a-traceparent"}) {
            OTEL.clearSpans();
            try (JobTrace.Handling _ = trace.open(message(traceparent), "sparta-jobs")) {
                assertThat(JobTrace.currentTraceparent()).isNotNull();
            }

            assertThat(onlySpan().getParentSpanContext().isValid()).as("no parent").isFalse();
        }
    }

    @Test
    void aFailedTryMarksTheSpanWithTheErrorsKindOnly() {
        try (JobTrace.Handling handling = trace.open(message(null), "sparta-jobs")) {
            handling.failed(new IOException("raw/secret-key unreadable"));
        }

        assertThat(onlySpan().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(onlySpan().getStatus().getDescription()).isEqualTo("java.io.IOException");
    }

    @Test
    void afterTheJobNoSpanIsCurrent() {
        try (JobTrace.Handling _ = trace.open(message(null), "sparta-jobs")) {
            assertThat(JobTrace.currentTraceparent()).isNotNull();
        }

        assertThat(JobTrace.currentTraceparent()).isNull();
    }

    @Test
    void withoutTheAgentVideosTraceparentIsPassedOnUnchanged() {
        String traceparent = "00-" + TRACE_ID + "-" + VIDEOS_SPAN + "-01";
        try (JobTrace.Handling _ = JobTrace.NONE.open(message(traceparent), "sparta-jobs")) {
            assertThat(JobTrace.currentTraceparent()).isEqualTo(traceparent);
        }
        try (JobTrace.Handling _ = JobTrace.NONE.open(message(null), "sparta-jobs")) {
            assertThat(JobTrace.currentTraceparent()).as("no trace at all").isNull();
        }
    }
}
