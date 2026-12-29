package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The queue URL of sparta-jobs, like platform-listener's; without the account id the start stops, naming it. */
class JobConsumerConfigurationTest {

    @Test
    void theQueueUrlIsBuiltFromTheRegionAndTheAccount() {
        assertThat(JobConsumerConfiguration.queueUrl("eu-west-1", "123456789012"))
                .isEqualTo("https://sqs.eu-west-1.amazonaws.com/123456789012/sparta-jobs");
    }

    @Test
    void aMissingAccountIdIsNamed() {
        for (String accountId : new String[] {null, "", " "}) {
            assertThatThrownBy(() -> JobConsumerConfiguration.queueUrl("eu-west-1", accountId))
                    .hasMessageContaining("sparta.aws.account-id");
        }
    }
}
