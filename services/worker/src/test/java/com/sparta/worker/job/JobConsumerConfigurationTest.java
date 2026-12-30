package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The queue URLs (sparta-jobs, sparta-results), like platform-listener's; without the account id the start stops. */
class JobConsumerConfigurationTest {

    @Test
    void theQueueUrlIsBuiltFromTheRegionAndTheAccount() {
        assertThat(JobConsumerConfiguration.queueUrl("eu-west-1", "123456789012", "sparta-jobs"))
                .isEqualTo("https://sqs.eu-west-1.amazonaws.com/123456789012/sparta-jobs");
        assertThat(JobConsumerConfiguration.queueUrl("eu-west-1", "123456789012", "sparta-results"))
                .isEqualTo("https://sqs.eu-west-1.amazonaws.com/123456789012/sparta-results");
    }

    @Test
    void aMissingAccountIdIsNamed() {
        for (String accountId : new String[] {null, "", " "}) {
            assertThatThrownBy(() -> JobConsumerConfiguration.queueUrl("eu-west-1", accountId, "sparta-results"))
                    .hasMessageContaining("sparta.aws.account-id").hasMessageContaining("sparta-results");
        }
    }
}
