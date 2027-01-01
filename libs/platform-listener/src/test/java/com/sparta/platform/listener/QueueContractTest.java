package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/** The queues of the real contracts/asyncapi/events.yaml, as bundled in the library jar (PLT-05). */
class QueueContractTest {

    private final QueueContract contract = QueueContract.load();

    @Test
    void aConsumerQueueHasItsTypesItsDlqLimitAndItsConsumerSettings() {
        var queue = contract.queue("sparta-chat--account-events");
        assertThat(queue.types()).containsExactlyInAnyOrder("account.created", "account.renamed", "account.suspended",
                "account.reactivated", "account.removed");
        assertThat(queue.maxReceiveCount()).isEqualTo(5);
        assertThat(queue.batchSize()).isEqualTo(10);
        assertThat(queue.concurrency()).isEqualTo(5);
    }

    @Test
    void theJobsQueueIsReadOneMessageAtATime() {
        var jobs = contract.queue("sparta-jobs");
        assertThat(jobs.batchSize()).isEqualTo(1);
        assertThat(jobs.concurrency()).isEqualTo(1);
        assertThat(jobs.types()).isNotEmpty();
    }

    @Test
    void topicsAreNotQueuesAndUnknownQueuesUseTheDefaults() {
        assertThat(contract.queue("sparta-video-events")).isNull();
        assertThat(contract.queue("sparta-nobody--listens")).isNull();
        assertThat(contract.maxReceiveCount("sparta-nobody--listens")).isEqualTo(5);   // x-queue-defaults
    }

    @Test
    void aQueuesOwnRedriveLimitWinsOverTheDefault() {
        String yaml = """
                channels:
                  testQueue:
                    address: sparta-test--events
                    messages:
                      ping: {$ref: '#/components/messages/ping'}
                    bindings:
                      sqs:
                        queue:
                          name: sparta-test--events
                          redrivePolicy: {maxReceiveCount: 3}
                    x-consumer: {batchSize: 4, concurrency: 2}
                components:
                  x-queue-defaults: {maxReceiveCount: 5}
                  messages:
                    ping: {name: test.ping}
                """;
        var custom = QueueContract.parse(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
        var queue = custom.queue("sparta-test--events");
        assertThat(queue.types()).containsExactly("test.ping");
        assertThat(queue.maxReceiveCount()).isEqualTo(3);
        assertThat(custom.maxReceiveCount("sparta-test--events")).isEqualTo(3);
        assertThat(queue.batchSize()).isEqualTo(4);
        assertThat(queue.concurrency()).isEqualTo(2);
    }
}
