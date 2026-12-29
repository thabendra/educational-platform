package com.sparta.worker.job;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import com.sparta.contracts.events.ProcessVideo;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

/**
 * The Worker's one consumer of sparta-jobs (WRK-01): one message at a time (batch size 1, concurrency 1), acknowledged
 * by hand. Not PLT-05's listener: that one needs a database and expects handlers far shorter than a 40-minute encode.
 *
 * <pre>
 * receive 1 (long poll 20 s, ApproximateReceiveCount)
 *   └─ not a valid process.video → ERROR job.malformed, left alone (back after the visibility timeout, DLQ after 5)
 *   └─ heartbeat on → {@link JobHandler} → heartbeat off
 *        returned     → delete the message
 *        threw        → visibility 0: back at once (WRK-06's retry rule)
 *        interrupted  → visibility 0 (the pod stops; another pod starts the job again)
 * </pre>
 *
 * Stopping (scale-in, rollout) stops receiving, interrupts the running job and waits for its release, at most
 * {@code stopTimeout}: within the pod's grace period.
 */
public final class JobPoller implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(JobPoller.class);
    static final String HEARTBEATS = "worker.heartbeats";
    private static final Duration WAIT_TIME = Duration.ofSeconds(20);             // events.yaml receiveMessageWaitTime
    private static final Duration RETRY_PAUSE = Duration.ofSeconds(1);
    private static final Duration WRONG_SETTINGS_PAUSE = Duration.ofMinutes(1);
    private static final long WARN_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

    private final SqsAsyncClient sqs;
    private final String queueUrl;
    private final Visibility visibility;
    private final JobHandler handler;
    private final Duration heartbeatEvery;
    private final Duration stopTimeout;
    private final Counter heartbeats;
    private final ScheduledExecutorService scheduler;

    private volatile boolean running;
    private volatile Thread loop;
    private volatile CompletableFuture<ReceiveMessageResponse> receiving;
    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private Duration hideFor;
    private long warnedAt = System.nanoTime() - WARN_EVERY_NANOS;

    /**
     * @param heartbeatEvery worker.visibility-heartbeat-sec; must be shorter than the queue's visibility timeout
     * @param stopTimeout    how long {@link #stop()} waits for the running job to let its message go
     */
    public JobPoller(SqsAsyncClient sqs, String queueUrl, JobHandler handler, Duration heartbeatEvery,
            Duration stopTimeout, MeterRegistry meters) {
        this.sqs = sqs;
        this.queueUrl = queueUrl;
        this.visibility = new Visibility(sqs, queueUrl);
        this.handler = handler;
        this.heartbeatEvery = heartbeatEvery;
        this.stopTimeout = stopTimeout;
        this.heartbeats = Counter.builder(HEARTBEATS).description("Visibility extended while a job runs")
                .register(meters);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon()
                .name("worker-heartbeat").factory());
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        loop = Thread.ofPlatform().name("worker-jobs").start(this::poll);
        log.atInfo().addKeyValue("event", "worker.consumer_started").addKeyValue("queueUrl", queueUrl)
                .log("worker.consumer_started");
    }

    private void poll() {
        while (running) {
            try {
                Duration hide = hideFor();
                if (hide == null) {
                    continue;
                }
                for (Message message : receive()) {
                    run(message, hide);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** The queue's visibility timeout, read once; null (after a pause) while SQS can't say or the setting is wrong. */
    private Duration hideFor() throws InterruptedException {
        if (hideFor != null) {
            return hideFor;
        }
        Duration timeout;
        try {
            timeout = visibility.timeout();
        } catch (RuntimeException e) {
            warnNowAndThen("worker.receive_failed", e);
            stopSignal.await(RETRY_PAUSE.toMillis(), TimeUnit.MILLISECONDS);
            return null;
        }
        if (heartbeatEvery.compareTo(timeout) >= 0) {
            // A job's message would reappear between two beats and run twice: take no job until it is fixed.
            log.atError().addKeyValue("event", "worker.heartbeat_too_slow")
                    .addKeyValue("heartbeatSec", heartbeatEvery.toSeconds())
                    .addKeyValue("visibilityTimeoutSec", timeout.toSeconds())
                    .log("worker.heartbeat_too_slow: sparta.worker.visibility-heartbeat-sec must be shorter than the "
                            + "queue's visibility timeout");
            stopSignal.await(WRONG_SETTINGS_PAUSE.toMillis(), TimeUnit.MILLISECONDS);
            return null;
        }
        hideFor = timeout;
        return timeout;
    }

    private List<Message> receive() throws InterruptedException {
        try {
            receiving = sqs.receiveMessage(request -> request.queueUrl(queueUrl)
                    .maxNumberOfMessages(1)
                    .waitTimeSeconds((int) WAIT_TIME.toSeconds())
                    .messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT));
            return receiving.join().messages();
        } catch (RuntimeException e) {
            if (!running) {
                return List.of();                                // the long poll was cancelled by stop()
            }
            warnNowAndThen("worker.receive_failed", e);
            stopSignal.await(RETRY_PAUSE.toMillis(), TimeUnit.MILLISECONDS);
            return List.of();
        } finally {
            receiving = null;
        }
    }

    private void run(Message message, Duration hide) throws InterruptedException {
        ProcessVideo job;
        try {
            job = JobMessage.read(message.body());
        } catch (JobMessage.Malformed e) {
            log.atError().addKeyValue("event", "job.malformed").addKeyValue("messageId", message.messageId())
                    .addKeyValue("reason", e.getMessage()).log("job.malformed: left on the queue");
            return;
        }
        int receiveCount = receiveCount(message);
        log.atInfo().addKeyValue("event", "job.started").addKeyValue("jobId", job.jobId())
                .addKeyValue("videoId", job.videoId()).addKeyValue("receiveCount", receiveCount).log("job.started");
        String receipt = message.receiptHandle();
        boolean over = false;
        boolean stopping = false;
        Visibility.Heartbeat beat = visibility.heartbeat(receipt, heartbeatEvery, hide, scheduler, heartbeats);
        try {
            handler.handle(new JobHandler.Job(job, receiveCount, message.messageId()));
            over = true;
        } catch (InterruptedException e) {
            stopping = true;
        } catch (IOException | RuntimeException | Error e) {     // never lose the loop over one job
            log.atWarn().addKeyValue("event", "job.try_failed").addKeyValue("jobId", job.jobId())
                    .addKeyValue("videoId", job.videoId()).addKeyValue("receiveCount", receiveCount)
                    .addKeyValue("error", e.getClass().getName()).log("job.try_failed: back to the queue at once");
        } finally {
            beat.close();                                        // before a release, which it must never undo
        }
        if (over) {
            delete(receipt, job);
        } else {
            visibility.release(receipt);
        }
        if (stopping) {
            log.atInfo().addKeyValue("event", "job.released").addKeyValue("jobId", job.jobId())
                    .log("job.released: the pod stops; the job starts again elsewhere");
            throw new InterruptedException("stopping");
        }
    }

    static int receiveCount(Message message) {
        try {
            return Integer.parseInt(message.attributes().getOrDefault(
                    MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "1"));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private void delete(String receipt, ProcessVideo job) {
        try {
            sqs.deleteMessage(request -> request.queueUrl(queueUrl).receiptHandle(receipt)).join();
        } catch (RuntimeException e) {
            // It comes back after the visibility timeout and is done again: the done marker makes that cheap.
            log.atWarn().addKeyValue("event", "job.delete_failed").addKeyValue("jobId", job.jobId())
                    .addKeyValue("error", e.getClass().getName()).log("job.delete_failed");
        }
    }

    private void warnNowAndThen(String event, RuntimeException e) {
        long now = System.nanoTime();
        if (now - warnedAt >= WARN_EVERY_NANOS) {
            warnedAt = now;
            log.atWarn().addKeyValue("event", event).addKeyValue("error", e.getClass().getName()).log(event);
        }
    }

    /** Stops receiving, interrupts the running job and waits up to the stop timeout for its message to be let go. */
    @Override
    public void stop() {
        Thread polling;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            polling = loop;
        }
        stopSignal.countDown();
        CompletableFuture<ReceiveMessageResponse> inFlight = receiving;
        if (inFlight != null) {
            inFlight.cancel(true);
        }
        polling.interrupt();
        try {
            if (!polling.join(stopTimeout)) {
                log.atWarn().addKeyValue("event", "worker.stop_timeout")
                        .log("worker.stop_timeout: the job's message comes back after the visibility timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        scheduler.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
