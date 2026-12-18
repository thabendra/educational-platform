package com.sparta.platform.outbox;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import com.sparta.platform.outbox.OutboxMessages.Message;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;

import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishBatchRequestEntry;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;

/**
 * Sends claimed rows to SNS and SQS, and email rows to SES (PLT-04 main flow step 5), with no transaction and no
 * lock held.
 * Rows are grouped by destination and split into calls of at most 10 messages and 256 KB (the brokers' batch
 * limits); all calls run at the same time on virtual threads, each with the publish timeout. The answer is per
 * row: accepted, or refused with the reason. A call that fails or times out refuses all of its rows (they may
 * still have arrived, so they may be sent twice: at least once). One bad destination fails only its own call.
 */
class OutboxSender {

    /** Most messages in one PublishBatch / SendMessageBatch call. */
    static final int MAX_MESSAGES_PER_CALL = 10;
    /** Most bytes in one batch call (SNS PublishBatch: 256 KB for all its messages together). */
    static final int MAX_BYTES_PER_CALL = 256 * 1024;

    /** What happened to each row: every row of {@link #send} is in exactly one of the two. */
    record Result(Set<UUID> accepted, Map<UUID, String> refused) {
    }

    private final SnsClient sns;
    private final SqsAsyncClient sqs;
    private final OutboxEmails emails;
    private final OutboxMessages messages;
    private final String region;
    private final String accountId;
    private final Duration timeout;
    private final OutboxMetrics metrics;
    private final OutboxTracing tracing;

    /** @param emails sends email rows through SES; null in a service without an SES client */
    OutboxSender(SnsClient sns, SqsAsyncClient sqs, OutboxEmails emails, OutboxMessages messages, String region,
            String accountId, Duration timeout, OutboxMetrics metrics, OutboxTracing tracing) {
        this.sns = sns;
        this.sqs = sqs;
        this.emails = emails;
        this.messages = messages;
        this.region = region;
        this.accountId = accountId;
        this.timeout = timeout;
        this.metrics = metrics;
        this.tracing = tracing;
    }

    Result send(List<OutboxRow> rows) {
        Set<UUID> accepted = ConcurrentHashMap.newKeySet();
        Map<UUID, String> refused = new ConcurrentHashMap<>();
        Map<UUID, Span> spans = new HashMap<>();                  // the publish span of each traced event row

        Map<String, List<Message>> byDestination = new LinkedHashMap<>();
        List<OutboxRow> emailRows = new ArrayList<>();
        for (OutboxRow row : rows) {
            try {
                Destination destination = Destination.parse(row.destination());
                if (destination.kind() == Destination.Kind.EMAIL) {
                    emailRows.add(row);                           // no listener to continue a trace (L3)
                    continue;
                }
                // Continue the request's trace: the listener becomes a child of this publish span (AC-10).
                Span span = tracing.startPublish(row.traceparent(), destination, row.id());
                String traceparent = null;
                if (span != null) {
                    spans.put(row.id(), span);
                    traceparent = OutboxTracing.traceparentOf(span);
                }
                byDestination.computeIfAbsent(row.destination(), key -> new ArrayList<>())
                        .add(messages.of(row, destination, traceparent));
            } catch (RuntimeException e) {                       // a row that can't become a message
                refused.put(row.id(), reason(e));
            }
        }

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            // Emails: one SES call each, all at the same time as the SNS / SQS calls.
            for (OutboxRow row : emailRows) {
                threads.submit(() -> {
                    long start = System.nanoTime();
                    String reason = emails == null ? "no SES client in this service"
                            : emails.send(row, Destination.parse(row.destination()));
                    metrics.call(row.destination(), Duration.ofNanos(System.nanoTime() - start));
                    if (reason == null) {
                        accepted.add(row.id());
                    } else {
                        refused.put(row.id(), reason);
                    }
                });
            }
            byDestination.forEach((stored, batch) -> {
                Destination destination = Destination.parse(stored);
                for (List<Message> call : calls(batch)) {
                    threads.submit(() -> sendCall(destination, call, accepted, refused));
                }
            });
        }                                                         // waits for every call

        for (OutboxRow row : rows) {
            if (!accepted.contains(row.id()) && !refused.containsKey(row.id())) {
                refused.put(row.id(), "the broker gave no answer for this message");
            }
        }
        spans.forEach((id, span) -> {
            String reason = refused.get(id);
            if (reason != null) {
                span.setStatus(StatusCode.ERROR, reason);
            }
            span.end();
        });
        return new Result(Set.copyOf(accepted), Map.copyOf(refused));
    }

    /** Splits one destination's messages into calls of at most 10 messages and 256 KB, in order. */
    static List<List<Message>> calls(List<Message> batch) {
        List<List<Message>> calls = new ArrayList<>();
        List<Message> current = new ArrayList<>();
        int bytes = 0;
        for (Message message : batch) {
            int size = message.size();
            if (!current.isEmpty()
                    && (current.size() == MAX_MESSAGES_PER_CALL || bytes + size > MAX_BYTES_PER_CALL)) {
                calls.add(current);
                current = new ArrayList<>();
                bytes = 0;
            }
            current.add(message);
            bytes += size;
        }
        if (!current.isEmpty()) {
            calls.add(current);
        }
        return calls;
    }

    private void sendCall(Destination destination, List<Message> call, Set<UUID> accepted,
            Map<UUID, String> refused) {
        long start = System.nanoTime();
        try {
            if (destination.kind() == Destination.Kind.TOPIC) {
                publishToTopic(destination, call, accepted, refused);
            } else {
                sendToQueue(destination, call, accepted, refused);
            }
        } catch (RuntimeException e) {                           // the whole call failed or timed out
            String reason = reason(e instanceof CompletionException && e.getCause() != null ? e.getCause() : e);
            for (Message message : call) {
                refused.put(message.eventId(), reason);
            }
        } finally {
            metrics.call(destination.kind().name().toLowerCase(java.util.Locale.ROOT) + ":" + destination.name(),
                    Duration.ofNanos(System.nanoTime() - start));
        }
    }

    private void publishToTopic(Destination destination, List<Message> call, Set<UUID> accepted,
            Map<UUID, String> refused) {
        var response = sns.publishBatch(request -> request
                .topicArn(destination.topicArn(region, accountId))
                .publishBatchRequestEntries(call.stream().map(OutboxSender::snsEntry).toList())
                .overrideConfiguration(o -> o.apiCallTimeout(timeout)));
        response.successful().forEach(ok -> accepted.add(UUID.fromString(ok.id())));
        response.failed().forEach(no -> refused.put(UUID.fromString(no.id()), no.code() + ": " + no.message()));
    }

    private void sendToQueue(Destination destination, List<Message> call, Set<UUID> accepted,
            Map<UUID, String> refused) {
        var response = sqs.sendMessageBatch(request -> request
                .queueUrl(destination.queueUrl(region, accountId))
                .entries(call.stream().map(OutboxSender::sqsEntry).toList())
                .overrideConfiguration(o -> o.apiCallTimeout(timeout))).join();
        response.successful().forEach(ok -> accepted.add(UUID.fromString(ok.id())));
        response.failed().forEach(no -> refused.put(UUID.fromString(no.id()), no.code() + ": " + no.message()));
    }

    private static PublishBatchRequestEntry snsEntry(Message message) {
        var attributes = new LinkedHashMap<String, software.amazon.awssdk.services.sns.model.MessageAttributeValue>();
        message.attributes().forEach((name, value) -> attributes.put(name,
                software.amazon.awssdk.services.sns.model.MessageAttributeValue.builder()
                        .dataType(value[0]).stringValue(value[1]).build()));
        return PublishBatchRequestEntry.builder()
                .id(message.eventId().toString())                 // the answer names the row by its eventId
                .message(message.body())
                .messageAttributes(attributes)
                .build();
    }

    private static SendMessageBatchRequestEntry sqsEntry(Message message) {
        var attributes = new LinkedHashMap<String, software.amazon.awssdk.services.sqs.model.MessageAttributeValue>();
        message.attributes().forEach((name, value) -> attributes.put(name,
                software.amazon.awssdk.services.sqs.model.MessageAttributeValue.builder()
                        .dataType(value[0]).stringValue(value[1]).build()));
        return SendMessageBatchRequestEntry.builder()
                .id(message.eventId().toString())
                .messageBody(message.body())
                .messageAttributes(attributes)
                .build();
    }

    /** A short reason for last_error; never the payload. */
    private static String reason(Throwable e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
