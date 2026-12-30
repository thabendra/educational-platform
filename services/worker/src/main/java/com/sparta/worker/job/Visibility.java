package com.sparta.worker.job;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micrometer.core.instrument.Counter;

import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/**
 * A received message's visibility on sparta-jobs (WRK-01). PLT-05 names a {@code Visibility.extend} in
 * platform-listener that was never built, and that library needs a database: the Worker has its own (D77).
 * <ul>
 *   <li>{@link #heartbeat}: while a job runs, the message is hidden again every visibility-heartbeat-sec for the
 *       queue's own visibility timeout (900 s on AWS, events.yaml), so a long encode never reappears to another pod
 *       (BR-PR-04, D78);</li>
 *   <li>{@link #release}: visibility 0 after a failed try or on shutdown: another pod takes it at once.</li>
 * </ul>
 */
final class Visibility {

    private static final Logger log = LoggerFactory.getLogger(Visibility.class);

    private final SqsAsyncClient sqs;
    private final String queueUrl;

    Visibility(SqsAsyncClient sqs, String queueUrl) {
        this.sqs = sqs;
        this.queueUrl = queueUrl;
    }

    /** The queue's VisibilityTimeout, as SQS has it (Terraform sets it from events.yaml). */
    Duration timeout() {
        String seconds = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.VISIBILITY_TIMEOUT)).join()
                .attributes().get(QueueAttributeName.VISIBILITY_TIMEOUT);
        return Duration.ofSeconds(Long.parseLong(seconds));
    }

    /** Hides the message for {@code hideFor} from now (SQS ChangeMessageVisibility). */
    void extend(String receiptHandle, Duration hideFor) {
        sqs.changeMessageVisibility(request -> request.queueUrl(queueUrl).receiptHandle(receiptHandle)
                .visibilityTimeout((int) hideFor.toSeconds())).join();
    }

    /** Visibility 0: the message comes back at once. A failure only logs: the message then comes back later. */
    void release(String receiptHandle) {
        try {
            extend(receiptHandle, Duration.ZERO);
        } catch (RuntimeException e) {
            log.atWarn().addKeyValue("event", "worker.release_failed").addKeyValue("error", e.getClass().getName())
                    .log("worker.release_failed: the job comes back after the visibility timeout");
        }
    }

    /**
     * Starts hiding the message again every {@code every}, each time for {@code hideFor}. Close it to stop: once
     * {@code close} returns, no more extend is sent, so a {@link #release} after it is never undone.
     */
    Heartbeat heartbeat(String receiptHandle, Duration every, Duration hideFor, ScheduledExecutorService scheduler,
            Counter beats) {
        return new Heartbeat(receiptHandle, every, hideFor, scheduler, beats);
    }

    final class Heartbeat implements AutoCloseable {

        private final String receiptHandle;
        private final Duration hideFor;
        private final Counter beats;
        private final ScheduledFuture<?> task;
        private boolean closed;

        private Heartbeat(String receiptHandle, Duration every, Duration hideFor, ScheduledExecutorService scheduler,
                Counter beats) {
            this.receiptHandle = receiptHandle;
            this.hideFor = hideFor;
            this.beats = beats;
            long millis = every.toMillis();
            this.task = scheduler.scheduleAtFixedRate(this::beat, millis, millis, TimeUnit.MILLISECONDS);
        }

        private synchronized void beat() {
            if (closed) {
                return;
            }
            try {
                extend(receiptHandle, hideFor);
                beats.increment();
            } catch (RuntimeException e) {
                // The next beat tries again; the message stays hidden until the last good one runs out.
                log.atWarn().addKeyValue("event", "worker.heartbeat_failed")
                        .addKeyValue("error", e.getClass().getName()).log("worker.heartbeat_failed");
            }
        }

        @Override
        public synchronized void close() {
            closed = true;
            task.cancel(false);
        }
    }
}
