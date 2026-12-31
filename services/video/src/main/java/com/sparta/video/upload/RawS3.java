package com.sparta.video.upload;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.awspring.cloud.autoconfigure.s3.S3ClientCustomizer;

import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

/**
 * Video's S3 client for sparta-raw (VID-02, resilience): Spring Cloud AWS builds the S3Client and the S3Presigner
 * (region, credentials, and on kind and in the tests LocalStack's endpoint); this adds the limits of each call. An
 * attempt that takes longer than s3.timeout-ms fails, and the SDK tries s3.max-attempts times in all (2: one retry),
 * so a start never waits more than about 4 s for S3 before its 503. The presigner makes no call: it only signs.
 */
@Configuration(proxyBeanMethods = false)
class RawS3 {

    /**
     * The settings of contracts/config/config-catalogue.yaml (video.s3.*). A missing or wrong value stops start-up.
     *
     * @param rawBucket   the raw uploads' bucket (sparta-raw; on AWS sparta-raw-&lt;account id&gt;)
     * @param timeoutMs   the longest time of one attempt of a call
     * @param maxAttempts the attempts of a call, the first one included
     * @param completeTimeoutMs the longest time of one attempt of CompleteMultipartUpload, which can take long for
     *                          many parts (VID-04)
     */
    @ConfigurationProperties("sparta.video.s3")
    record Settings(String rawBucket, Integer timeoutMs, Integer maxAttempts, Integer completeTimeoutMs) {

        Settings {
            if (rawBucket == null || rawBucket.isBlank()) {
                throw new IllegalArgumentException("setting sparta.video.s3.raw-bucket must be set");
            }
            rawBucket = rawBucket.strip();
            if (timeoutMs == null || timeoutMs < 1) {
                throw new IllegalArgumentException("setting sparta.video.s3.timeout-ms must be at least 1, not "
                        + timeoutMs);
            }
            if (maxAttempts == null || maxAttempts < 1 || maxAttempts > 10) {
                throw new IllegalArgumentException("setting sparta.video.s3.max-attempts must be from 1 to 10, not "
                        + maxAttempts);
            }
            if (completeTimeoutMs == null || completeTimeoutMs < timeoutMs) {
                throw new IllegalArgumentException("setting sparta.video.s3.complete-timeout-ms must be at least"
                        + " timeout-ms (" + timeoutMs + "), not " + completeTimeoutMs);
            }
        }

        Duration attemptTimeout() {
            return Duration.ofMillis(timeoutMs);
        }

        Duration completeAttemptTimeout() {
            return Duration.ofMillis(completeTimeoutMs);
        }
    }

    @Bean
    S3ClientCustomizer rawS3Limits(Settings settings) {
        return builder -> limit(builder, settings);
    }

    /** The call limits on a builder; the tests use it on theirs. */
    static S3ClientBuilder limit(S3ClientBuilder builder, Settings settings) {
        ClientOverrideConfiguration current = builder.overrideConfiguration();
        return builder.overrideConfiguration((current == null ? ClientOverrideConfiguration.builder()
                : current.toBuilder())
                .apiCallAttemptTimeout(settings.attemptTimeout())
                .retryStrategy(AwsRetryStrategy.standardRetryStrategy().toBuilder()
                        .maxAttempts(settings.maxAttempts()).build())
                .build());
    }
}
