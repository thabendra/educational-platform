package com.sparta.video;

import java.net.URI;
import java.util.Map;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/**
 * LocalStack for Video's Spring tests: SQS with the queue Video listens on, as PLT-12 makes it on kind (its DLQ too),
 * the raw bucket (VID-02), and the settings that point Video at it. Every whole-Video test needs it: the listener refuses to start without
 * sparta.aws.account-id or its queue (VID-01).
 */
public final class TestAws {

    public static final String ACCOUNT_EVENTS = "sparta-video--account-events";
    /** Engagement's totals (VID-19). */
    public static final String ENGAGEMENT_EVENTS = "sparta-video--engagement-events";
    public static final String RAW_BUCKET = "sparta-raw";
    public static final String MEDIA_BUCKET = "sparta-media";
    /** A cursor key made per test run (32 random bytes, base64): no key is kept in git. */
    public static final String CURSOR_KEY = java.util.Base64.getEncoder().encodeToString(
            new java.security.SecureRandom().generateSeed(32));
    /** The Worker's queue: process.video (VID-04). */
    public static final String JOBS = "sparta-jobs";
    /** The Worker's answers: processing.result (VID-07). */
    public static final String RESULTS = "sparta-results";
    /** Video's topic, and a test queue subscribed to it (what Notification would get). */
    public static final String VIDEO_EVENTS = "sparta-video-events";
    public static final String VIDEO_EVENTS_READER = "video-test--video-events";

    private TestAws() {
    }

    public static LocalStackContainer create() {
        return new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));
    }

    /** The settings, and the queues made before the application starts (the values are read at its start). */
    public static void settings(DynamicPropertyRegistry registry, LocalStackContainer aws) {
        registry.add("sparta.video.stream.key-file", () -> TestStreamKey.file().toString());   // VID-10
        registry.add("sparta.cursor.current-key", () -> CURSOR_KEY);   // VID-11: the History cursors (CON-04)
        registry.add("spring.cloud.aws.endpoint", () -> aws.getEndpoint().toString());
        registry.add("spring.cloud.aws.region.static", aws::getRegion);
        registry.add("spring.cloud.aws.credentials.access-key", aws::getAccessKey);
        registry.add("spring.cloud.aws.credentials.secret-key", aws::getSecretKey);
        registry.add("spring.cloud.aws.s3.path-style-access-enabled", () -> "true");
        registry.add("sparta.video.s3.raw-bucket", () -> {
            try (S3Client s3 = s3(aws)) {
                for (String bucket : java.util.List.of(RAW_BUCKET, MEDIA_BUCKET)) {
                    if (s3.listBuckets().buckets().stream().noneMatch(b -> b.name().equals(bucket))) {
                        s3.createBucket(b -> b.bucket(bucket));
                    }
                }
            }
            return RAW_BUCKET;
        });
        registry.add("sparta.aws.account-id", () -> {
            try (SqsClient sqs = sqs(aws)) {
                sqs.createQueue(q -> q.queueName(ACCOUNT_EVENTS + "-dlq"));
                sqs.createQueue(q -> q.queueName(ACCOUNT_EVENTS));
                sqs.createQueue(q -> q.queueName(ENGAGEMENT_EVENTS + "-dlq"));
                sqs.createQueue(q -> q.queueName(ENGAGEMENT_EVENTS));
                sqs.createQueue(q -> q.queueName(JOBS));
                sqs.createQueue(q -> q.queueName(RESULTS + "-dlq"));
                sqs.createQueue(q -> q.queueName(RESULTS));
                String reader = sqs.createQueue(q -> q.queueName(VIDEO_EVENTS_READER)).queueUrl();
                String readerArn = sqs.getQueueAttributes(a -> a.queueUrl(reader)
                        .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
                try (SnsClient sns = sns(aws)) {
                    String topic = sns.createTopic(t -> t.name(VIDEO_EVENTS)).topicArn();
                    sns.subscribe(s -> s.topicArn(topic).protocol("sqs").endpoint(readerArn)
                            .attributes(Map.of("RawMessageDelivery", "true")));
                }
            }
            return "000000000000";
        });
    }

    /** A plain S3 client on LocalStack (path style: the bucket in the path, not the host name). */
    public static S3Client s3(LocalStackContainer aws) {
        return S3Client.builder().endpointOverride(aws.getEndpoint()).region(Region.of(aws.getRegion()))
                .forcePathStyle(true).credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(aws.getAccessKey(), aws.getSecretKey()))).build();
    }

    public static SnsClient sns(LocalStackContainer aws) {
        return SnsClient.builder().endpointOverride(aws.getEndpoint()).region(Region.of(aws.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(aws.getAccessKey(), aws.getSecretKey()))).build();
    }

    public static SqsClient sqs(LocalStackContainer aws) {
        URI endpoint = aws.getEndpoint();
        return SqsClient.builder().endpointOverride(endpoint).region(Region.of(aws.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(aws.getAccessKey(), aws.getSecretKey()))).build();
    }
}
