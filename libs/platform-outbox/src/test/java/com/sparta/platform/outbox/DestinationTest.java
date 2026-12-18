package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Destination parsing and ARN / URL building (PLT-04 unit tests). */
class DestinationTest {

    @Test
    void theThreeKindsAreRead() {
        assertThat(Destination.parse("topic:sparta-video-events"))
                .isEqualTo(new Destination(Destination.Kind.TOPIC, "sparta-video-events"));
        assertThat(Destination.parse("queue:sparta-jobs"))
                .isEqualTo(new Destination(Destination.Kind.QUEUE, "sparta-jobs"));
        assertThat(Destination.parse("email:password_changed"))
                .isEqualTo(new Destination(Destination.Kind.EMAIL, "password_changed"));
    }

    @Test
    void aTopicBecomesItsArn() {
        assertThat(Destination.parse("topic:sparta-video-events").topicArn("eu-west-1", "000000000000"))
                .isEqualTo("arn:aws:sns:eu-west-1:000000000000:sparta-video-events");
    }

    @Test
    void aQueueBecomesItsUrl() {
        assertThat(Destination.parse("queue:sparta-jobs").queueUrl("eu-west-1", "123456789012"))
                .isEqualTo("https://sqs.eu-west-1.amazonaws.com/123456789012/sparta-jobs");
    }

    @Test
    void aTopicHasNoQueueUrlAndAQueueNoArn() {
        assertThatThrownBy(() -> Destination.parse("topic:sparta-video-events").queueUrl("eu-west-1", "1"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> Destination.parse("queue:sparta-jobs").topicArn("eu-west-1", "1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anythingElseIsRefusedNamingIt() {
        for (String wrong : new String[] {"sparta-jobs", "bucket:sparta-x", "topic:", ":x"}) {
            assertThatThrownBy(() -> Destination.parse(wrong))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(wrong);
        }
        assertThatThrownBy(() -> Destination.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
