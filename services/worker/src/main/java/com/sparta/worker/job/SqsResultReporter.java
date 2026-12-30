package com.sparta.worker.job;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.github.f4b6a3.uuid.UuidCreator;
import com.sparta.contracts.events.Channels;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult;
import com.sparta.contracts.events.ProcessingResult.Outcome;
import com.sparta.contracts.events.ProcessingResult.Reason;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends a job's {@code processing.result} to sparta-results (WRK-06), with SendMessage: the Worker has no database,
 * so no outbox. The body is the result itself (a work-queue message has no envelope), every field written, null when
 * it has no value and {@code qualities} empty (D99). The attributes are the ones Video's outbox sends and its listener
 * reads (PLT-04, PLT-05):
 *
 * <pre>
 * type           String  processing.result
 * schemaVersion  Number  1
 * eventId        String  a new UUIDv7 (§8.2)
 * traceparent    String  the job's span (D98), when there is a trace
 * </pre>
 *
 * It returns once SQS has accepted the message, so the job's message is deleted only after that (NFR-RE-07); when SQS
 * does not accept it, it throws {@link ResultReporter.Unsent}. A result sent twice is harmless: Video's updates are
 * conditional (VID-07).
 */
@Component
public class SqsResultReporter implements ResultReporter {

    /** One SendMessage call, its SDK retries included; the job's heartbeat keeps its message hidden meanwhile. */
    static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final SqsAsyncClient sqs;
    private final String queueUrl;

    @Autowired
    public SqsResultReporter(SqsAsyncClient sqs, @Value("${sparta.aws.account-id:}") String accountId) {
        this(JobConsumerConfiguration.queueUrl(sqs, accountId, Channels.RESULTS), sqs);
    }

    private SqsResultReporter(String queueUrl, SqsAsyncClient sqs) {
        this.sqs = sqs;
        this.queueUrl = queueUrl;
    }

    /** A reporter to the queue at {@code queueUrl}: one queue per test. */
    static SqsResultReporter toQueue(SqsAsyncClient sqs, String queueUrl) {
        return new SqsResultReporter(queueUrl, sqs);
    }

    @Override
    public void done(ProcessVideo job, String metaJson) {
        StreamMeta meta = StreamMeta.read(metaJson);
        send(new ProcessingResult(job.jobId(), job.videoId(), job.attempt(), Outcome.DONE, null,
                meta.durationSec().longValue(), meta.width().longValue(), meta.height().longValue(),
                meta.qualities().stream().map(Integer::longValue).toList(), meta.hlsManifestKey(),
                meta.dashManifestKey(), meta.thumbnailKey()));
    }

    @Override
    public void rejected(ProcessVideo job, Reason reason) {
        send(without(job, Outcome.REJECTED, reason));
    }

    @Override
    public void failed(ProcessVideo job) {
        send(without(job, Outcome.FAILED, Reason.INTERNAL));
    }

    /** A result with no streams: REJECTED or FAILED. */
    private static ProcessingResult without(ProcessVideo job, Outcome outcome, Reason reason) {
        return new ProcessingResult(job.jobId(), job.videoId(), job.attempt(), outcome, reason, null, null, null,
                List.of(), null, null, null);
    }

    private void send(ProcessingResult result) {
        String body = JSON.writeValueAsString(result);
        Map<String, MessageAttributeValue> attributes = attributes(UuidCreator.getTimeOrderedEpoch(),
                JobTrace.currentTraceparent());
        try {
            sqs.sendMessage(request -> request.queueUrl(queueUrl).messageBody(body).messageAttributes(attributes)
                    .overrideConfiguration(call -> call.apiCallTimeout(SEND_TIMEOUT))).join();
        } catch (CompletionException | SdkException e) {
            throw new Unsent(e instanceof CompletionException && e.getCause() != null ? e.getCause() : e);
        }
    }

    static Map<String, MessageAttributeValue> attributes(UUID eventId, String traceparent) {
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put("type", text(EventTypes.PROCESSING_RESULT.type()));
        attributes.put("schemaVersion", MessageAttributeValue.builder().dataType("Number")
                .stringValue(Integer.toString(EventTypes.PROCESSING_RESULT.schemaVersion())).build());
        attributes.put("eventId", text(eventId.toString()));
        if (traceparent != null) {
            attributes.put(JobTrace.TRACEPARENT, text(traceparent));
        }
        return attributes;
    }

    private static MessageAttributeValue text(String value) {
        return MessageAttributeValue.builder().dataType("String").stringValue(value).build();
    }
}
