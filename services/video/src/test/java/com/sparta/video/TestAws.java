package com.sparta.video;

import java.net.URI;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;

/**
 * LocalStack for Video's Spring tests: SQS with the queue Video listens on, as PLT-12 makes it on kind (its DLQ too),
 * the raw bucket (VID-02), and the settings that point Video at it. Every whole-Video test needs it: the listener refuses to start without
 * sparta.aws.account-id or its queue (VID-01).
 */
public final class TestAws {

    public static final String ACCOUNT_EVENTS = "sparta-video--account-events";
    public static final String RAW_BUCKET = "sparta-raw";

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
        registry.add("spring.cloud.aws.s3.path-style-access-enabled", () -> "true");
        registry.add("sparta.video.s3.raw-bucket", () -> {
            try (S3Client s3 = s3(aws)) {
                if (s3.listBuckets().buckets().stream().noneMatch(b -> b.name().equals(RAW_BUCKET))) {
                    s3.createBucket(b -> b.bucket(RAW_BUCKET));
                }
            }
            return RAW_BUCKET;
        });
        registry.add("sparta.aws.account-id", () -> {
            try (SqsClient sqs = sqs(aws)) {
                sqs.createQueue(q -> q.queueName(ACCOUNT_EVENTS + "-dlq"));
                sqs.createQueue(q -> q.queueName(ACCOUNT_EVENTS));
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

    public static SqsClient sqs(LocalStackContainer aws) {
        URI endpoint = aws.getEndpoint();
        return SqsClient.builder().endpointOverride(endpoint).region(Region.of(aws.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(aws.getAccessKey(), aws.getSecretKey()))).build();
    }
}
