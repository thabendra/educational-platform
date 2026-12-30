package com.sparta.video;

import java.net.URI;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;

/**
 * LocalStack for Video's Spring tests: SQS with the queue Video listens on, as PLT-12 makes it on kind (its DLQ too),
 * and the settings that point Video at it. Every whole-Video test needs it: the listener refuses to start without
 * sparta.aws.account-id or its queue (VID-01).
 */
public final class TestAws {

    public static final String ACCOUNT_EVENTS = "sparta-video--account-events";

    private TestAws() {
    }

    public static LocalStackContainer create() {
        return new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));
    }

    /** The settings, and the queues made before the application starts (the values are read at its start). */
    public static void settings(DynamicPropertyRegistry registry, LocalStackContainer aws) {
        registry.add("spring.cloud.aws.endpoint", () -> aws.getEndpoint().toString());
        registry.add("spring.cloud.aws.region.static", aws::getRegion);
        registry.add("spring.cloud.aws.credentials.access-key", aws::getAccessKey);
        registry.add("spring.cloud.aws.credentials.secret-key", aws::getSecretKey);
        registry.add("sparta.aws.account-id", () -> {
            try (SqsClient sqs = sqs(aws)) {
                sqs.createQueue(q -> q.queueName(ACCOUNT_EVENTS + "-dlq"));
                sqs.createQueue(q -> q.queueName(ACCOUNT_EVENTS));
            }
            return "000000000000";
        });
    }

    public static SqsClient sqs(LocalStackContainer aws) {
        URI endpoint = aws.getEndpoint();
        return SqsClient.builder().endpointOverride(endpoint).region(Region.of(aws.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(aws.getAccessKey(), aws.getSecretKey()))).build();
    }
}
