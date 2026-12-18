package com.sparta.platform.listener;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

/**
 * Receives one queue's messages and hands each to {@link MessageHandling} (PLT-05 main flow step 1, sub-problem 5):
 * <ul>
 *   <li>at most {@code concurrency} messages are handled at once; a receive asks for at most {@code batchSize} and
 *       only as many as there are free slots, long-polling up to {@code waitTime};</li>
 *   <li>each message runs on its own virtual thread, in its own transaction, and is deleted only when the handling
 *       says DELETE; a kept message comes back after the queue's visibility timeout;</li>
 *   <li>after 3 database failures in a row it stops receiving for {@code pause}: messages wait in SQS meanwhile;</li>
 *   <li>{@link #stop} stops receiving at once (a long poll in flight is cancelled), waits up to the stop timeout for
 *       running handlers and never interrupts them: an unfinished message is not deleted and comes back.</li>
 * </ul>
 */
final class QueuePoller {

    private static final Logger log = LoggerFactory.getLogger(QueuePoller.class);
    static final int DATABASE_FAILURES_BEFORE_PAUSE = 3;
    private static final long WARN_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

    private final SqsAsyncClient sqs;
    private final String queue;
    private final String queueUrl;
    private final int batchSize;
    private final int concurrency;
    private final Duration waitTime;
    private final Duration pause;
    private final MessageHandling handling;

    private final Semaphore slots;
    private final AtomicInteger databaseFailuresInARow = new AtomicInteger();
    private volatile long pausedUntilNanos;
    private volatile boolean running;
    private volatile Thread loop;
    private volatile CompletableFuture<ReceiveMessageResponse> receiving;
    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private long receiveWarnedAt = System.nanoTime() - WARN_EVERY_NANOS;

    QueuePoller(SqsAsyncClient sqs, String queue, String queueUrl, int batchSize, int concurrency, Duration waitTime,
            Duration pause, MessageHandling handling) {
        this.sqs = sqs;
        this.queue = queue;
        this.queueUrl = queueUrl;
        this.batchSize = Math.clamp(batchSize, 1, ListenerProperties.SQS_MAX_BATCH);
        this.concurrency = Math.max(1, concurrency);
        this.waitTime = waitTime;
        this.pause = pause;
        this.handling = handling;
        this.slots = new Semaphore(this.concurrency);
    }

    synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        loop = Thread.ofVirtual().name("listener-" + queue).start(this::poll);
        log.atInfo().addKeyValue("event", "listener.started").addKeyValue("queue", queue)
                .addKeyValue("batchSize", batchSize).addKeyValue("concurrency", concurrency).log("listener.started");
    }

    private void poll() {
        while (running) {
            try {
                long pausedFor = pausedUntilNanos - System.nanoTime();
                if (pausedFor > 0) {
                    stopSignal.await(pausedFor, TimeUnit.NANOSECONDS);
                    continue;
                }
                // Ask only for as many messages as can be handled now: one slot, plus any other free ones.
                slots.acquire();
                int asked = 1 + drainUpTo(batchSize - 1);
                List<Message> messages = receive(asked);
                slots.release(asked - messages.size());
                for (Message message : messages) {
                    Thread.ofVirtual().name("listener-" + queue + "-handler").start(() -> {
                        try {
                            handle(message);
                        } finally {
                            slots.release();
                        }
                    });
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private int drainUpTo(int extra) {
        int taken = 0;
        while (taken < extra && slots.tryAcquire()) {
            taken++;
        }
        return taken;
    }

    private List<Message> receive(int max) throws InterruptedException {
        if (!running) {
            return List.of();
        }
        try {
            receiving = sqs.receiveMessage(request -> request
                    .queueUrl(queueUrl)
                    .maxNumberOfMessages(max)
                    .waitTimeSeconds((int) waitTime.toSeconds())
                    .messageAttributeNames("All")
                    .messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT));
            return receiving.join().messages();
        } catch (RuntimeException e) {
            if (!running) {
                return List.of();                            // the long poll was cancelled by stop()
            }
            long now = System.nanoTime();
            if (now - receiveWarnedAt >= WARN_EVERY_NANOS) {
                receiveWarnedAt = now;
                log.atWarn().addKeyValue("event", "listener.receive_failed").addKeyValue("queue", queue)
                        .addKeyValue("error", MessageHandling.error(e)).log("listener.receive_failed");
            }
            stopSignal.await(1, TimeUnit.SECONDS);           // SQS unreachable: retry soon, quietly
            return List.of();
        } finally {
            receiving = null;
        }
    }

    private void handle(Message message) {
        Map<String, String> attributes = new HashMap<>();
        message.messageAttributes().forEach((name, value) -> {
            if (value.stringValue() != null) {
                attributes.put(name, value.stringValue());
            }
        });
        int receiveCount = receiveCount(message);
        MessageHandling.Decision decision;
        try {
            decision = handling.handle(queue, attributes, message.body(), receiveCount);
        } catch (RuntimeException | Error e) {                // never lose the loop over one message
            log.atError().addKeyValue("event", "listener.failed").addKeyValue("queue", queue)
                    .addKeyValue("error", MessageHandling.error(e)).log("listener.failed");
            return;
        }
        switch (decision) {
            case DELETE -> {
                databaseFailuresInARow.set(0);
                delete(message);
            }
            case KEEP -> databaseFailuresInARow.set(0);
            case KEEP_DATABASE_DOWN -> {
                if (databaseFailuresInARow.incrementAndGet() >= DATABASE_FAILURES_BEFORE_PAUSE) {
                    databaseFailuresInARow.set(0);
                    pausedUntilNanos = System.nanoTime() + pause.toNanos();
                    log.atWarn().addKeyValue("event", "listener.paused").addKeyValue("queue", queue)
                            .addKeyValue("pauseSec", pause.toSeconds()).log("listener.paused: the database is down");
                }
            }
        }
    }

    private static int receiveCount(Message message) {
        try {
            return Integer.parseInt(message.attributes().getOrDefault(
                    MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "1"));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private void delete(Message message) {
        try {
            sqs.deleteMessage(request -> request.queueUrl(queueUrl).receiptHandle(message.receiptHandle())).join();
        } catch (RuntimeException e) {
            // It comes back after the visibility timeout and is then a duplicate: skipped.
            log.atWarn().addKeyValue("event", "listener.delete_failed").addKeyValue("queue", queue)
                    .addKeyValue("error", MessageHandling.error(e)).log("listener.delete_failed");
        }
    }

    /**
     * Stops receiving and waits up to {@code timeout} for the running handlers.
     *
     * @return true when every handler finished in time
     */
    boolean stop(Duration timeout) {
        running = false;
        stopSignal.countDown();
        CompletableFuture<ReceiveMessageResponse> inFlight = receiving;
        if (inFlight != null) {
            inFlight.cancel(true);
        }
        Thread polling = loop;
        try {
            if (polling != null) {
                polling.join(Duration.ofSeconds(2));
            }
            boolean finished = slots.tryAcquire(concurrency, timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (finished) {
                slots.release(concurrency);
            } else {
                log.atWarn().addKeyValue("event", "listener.stop_timeout").addKeyValue("queue", queue)
                        .addKeyValue("stillRunning", concurrency - slots.availablePermits())
                        .log("listener.stop_timeout: unfinished messages come back to the queue");
            }
            return finished;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    boolean isRunning() {
        return running;
    }

    /** True while polling is paused after database failures. */
    boolean isPaused() {
        return pausedUntilNanos - System.nanoTime() > 0;
    }

    /** Messages being handled right now. */
    int handling() {
        return concurrency - slots.availablePermits();
    }

    String queue() {
        return queue;
    }
}
