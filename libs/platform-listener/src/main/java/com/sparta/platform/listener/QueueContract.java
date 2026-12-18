package com.sparta.platform.listener;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

/**
 * The queues of contracts/asyncapi/events.yaml, shipped inside this library (PLT-05): for each SQS queue its message
 * types, its maxReceiveCount (after which SQS moves a message to the DLQ) and the x-consumer batch size and
 * concurrency. PLT-12 creates the queues from the same file, so the listener and the queues agree.
 */
final class QueueContract {

    static final String RESOURCE = "sparta/contracts/events.yaml";

    /**
     * One queue.
     *
     * @param service     x-consumer.service: the only service that reads this queue (e.g. chat), or null
     * @param batchSize   x-consumer.batchSize, or null when the contract gives none
     * @param concurrency x-consumer.concurrency, or null when the contract gives none
     */
    record Queue(String address, Set<String> types, int maxReceiveCount, String service, Integer batchSize,
            Integer concurrency) {
    }

    private final Map<String, Queue> queues;
    private final int defaultMaxReceiveCount;

    private QueueContract(Map<String, Queue> queues, int defaultMaxReceiveCount) {
        this.queues = Map.copyOf(queues);
        this.defaultMaxReceiveCount = defaultMaxReceiveCount;
    }

    /** The bundled events.yaml. */
    static QueueContract load() {
        try (InputStream in = QueueContract.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " is not on the class path");
            }
            return parse(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static QueueContract parse(InputStream in) {
        var options = new LoaderOptions();
        options.setMaxAliasesForCollections(10_000);           // our own contract uses many YAML anchors
        Map<String, Object> events = new Yaml(options).load(in);
        Map<String, Object> components = map(events.get("components"));
        Map<String, Object> messages = map(components.get("messages"));
        int defaultMax = number(map(components.get("x-queue-defaults")).get("maxReceiveCount"), 5);

        Map<String, Queue> queues = new HashMap<>();
        for (Object value : map(events.get("channels")).values()) {
            Map<String, Object> channel = map(value);
            Map<String, Object> sqsQueue = map(map(map(channel.get("bindings")).get("sqs")).get("queue"));
            Object address = channel.get("address");
            if (sqsQueue.isEmpty() || address == null) {
                continue;                                        // an SNS topic, not a queue
            }
            Set<String> types = new LinkedHashSet<>();
            for (Object reference : map(channel.get("messages")).values()) {
                String ref = String.valueOf(map(reference).get("$ref"));
                String key = ref.substring(ref.lastIndexOf('/') + 1);
                Object name = map(messages.get(key)).get("name");
                if (name != null) {
                    types.add(name.toString());
                }
            }
            int maxReceiveCount = number(map(sqsQueue.get("redrivePolicy")).get("maxReceiveCount"), defaultMax);
            Map<String, Object> consumer = map(channel.get("x-consumer"));
            Object service = consumer.get("service");
            queues.put(address.toString(), new Queue(address.toString(), Set.copyOf(types), maxReceiveCount,
                    service == null ? null : service.toString(), (Integer) consumer.get("batchSize"),
                    (Integer) consumer.get("concurrency")));
        }
        return new QueueContract(queues, defaultMax);
    }

    /** The queue, or null when events.yaml has no such queue. */
    Queue queue(String address) {
        return queues.get(address);
    }

    /** After this many receives SQS moves the message to the DLQ (x-queue-defaults when the queue is unknown). */
    int maxReceiveCount(String address) {
        Queue queue = queues.get(address);
        return queue == null ? defaultMaxReceiveCount : queue.maxReceiveCount();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static int number(Object value, int otherwise) {
        return value instanceof Number n ? n.intValue() : otherwise;
    }
}
