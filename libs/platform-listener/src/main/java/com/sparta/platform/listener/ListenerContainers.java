package com.sparta.platform.listener;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.context.SmartLifecycle;

import software.amazon.awssdk.services.sqs.SqsAsyncClient;

/**
 * One {@link QueuePoller} per queue that has a {@link SpartaListener} in this service (PLT-05 main flow step 1).
 * Started with the service, after every handler was found; stopped first on shutdown (before the web server and the
 * database pool), giving running handlers shared.listener.stop-timeout-sec.
 */
final class ListenerContainers implements SmartLifecycle {

    private final ListenerRegistry registry;
    private final QueueContract contract;
    private final MessageHandling handling;
    private final SqsAsyncClient sqs;
    private final ListenerProperties settings;
    private final String region;
    private final String accountId;

    private final List<QueuePoller> pollers = new ArrayList<>();
    private volatile boolean running;

    /** @param accountId the AWS account of the queues (000000000000 on LocalStack), for their URLs */
    ListenerContainers(ListenerRegistry registry, QueueContract contract, MessageHandling handling, SqsAsyncClient sqs,
            ListenerProperties settings, String region, String accountId) {
        this.registry = registry;
        this.contract = contract;
        this.handling = handling;
        this.sqs = sqs;
        this.settings = settings;
        this.region = region;
        this.accountId = accountId;
    }

    /** {@code https://sqs.eu-west-1.amazonaws.com/000000000000/sparta-chat--video-events} (LocalStack reads it too). */
    static String queueUrl(String region, String accountId, String queue) {
        return "https://sqs." + region + ".amazonaws.com/" + accountId + "/" + queue;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        Set<String> queues = new TreeSet<>();
        registry.all().forEach(handler -> queues.add(handler.queue()));
        if (!queues.isEmpty() && (accountId == null || accountId.isBlank())) {
            throw new IllegalStateException("missing setting sparta.aws.account-id (SPARTA_AWS_ACCOUNT_ID): "
                    + "the listener builds its queue URLs from it");
        }
        for (String queue : queues) {
            QueueContract.Queue contracted = contract.queue(queue);
            int batchSize = contracted != null && contracted.batchSize() != null
                    ? contracted.batchSize() : settings.batchSize();
            int concurrency = contracted != null && contracted.concurrency() != null
                    ? contracted.concurrency() : settings.concurrency();
            QueuePoller poller = new QueuePoller(sqs, queue, queueUrl(region, accountId, queue), batchSize,
                    concurrency, settings.waitTime(), settings.pauseOnFailure(), handling);
            pollers.add(poller);
            poller.start();
        }
        running = true;
    }

    @Override
    public synchronized void stop() {
        // Stop receiving everywhere at once, then wait for the running handlers.
        List<Thread> stopping = new ArrayList<>();
        for (QueuePoller poller : pollers) {
            stopping.add(Thread.ofVirtual().start(() -> poller.stop(settings.stopTimeout())));
        }
        for (Thread thread : stopping) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        pollers.clear();
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** The highest phase stops first. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    /** The pollers, one per queue (for tests and checks). */
    List<QueuePoller> pollers() {
        return List.copyOf(pollers);
    }
}
