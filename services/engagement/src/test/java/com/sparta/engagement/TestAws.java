package com.sparta.engagement;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;

/**
 * LocalStack for Engagement's Spring tests: SQS with the two queues Engagement listens on, as PLT-12 makes them (their
 * DLQs too), and the settings that point Engagement at it. Every whole-Engagement test needs it: the listener refuses
 * to start without sparta.aws.account-id or its queues (ENG-01). Plus Engagement's topic, where the outbox relay
 * sends engagement.* (ENG-03).
 */
public final class TestAws {

    public static final String ACCOUNT_EVENTS = "sparta-engagement--account-events";
    public static final String VIDEO_EVENTS = "sparta-engagement--video-events";
    public static final String ENGAGEMENT_EVENTS = "sparta-engagement-events";
    /** A cursor key for the friends lists (CON-04, ENG-05): 32 random bytes in base64, new each run. */
    public static final String CURSOR_KEY = java.util.Base64.getEncoder().encodeToString(
            new java.security.SecureRandom().generateSeed(32));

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
        registry.add("sparta.cursor.current-key", () -> CURSOR_KEY);   // ENG-05: the friends lists' cursors
        registry.add("sparta.aws.account-id", () -> {
            try (SqsClient sqs = sqs(aws)) {
                for (String queue : new String[] {ACCOUNT_EVENTS, VIDEO_EVENTS}) {
                    sqs.createQueue(q -> q.queueName(queue + "-dlq"));
                    sqs.createQueue(q -> q.queueName(queue));
                }
            }
            try (SnsClient sns = SnsClient.builder().endpointOverride(aws.getEndpoint())
                    .region(Region.of(aws.getRegion())).credentialsProvider(StaticCredentialsProvider.create(
                            AwsBasicCredentials.create(aws.getAccessKey(), aws.getSecretKey()))).build()) {
                sns.createTopic(t -> t.name(ENGAGEMENT_EVENTS));
            }
            return "000000000000";
        });
    }

    public static SqsClient sqs(LocalStackContainer aws) {
        return SqsClient.builder().endpointOverride(aws.getEndpoint()).region(Region.of(aws.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(aws.getAccessKey(), aws.getSecretKey()))).build();
    }
}
