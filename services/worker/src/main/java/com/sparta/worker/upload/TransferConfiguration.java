package com.sparta.worker.upload;

import java.net.URI;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.sparta.worker.WorkerProperties;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.regions.providers.AwsRegionProvider;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3CrtAsyncClientBuilder;
import software.amazon.awssdk.transfer.s3.S3TransferManager;

/**
 * The stream upload's client (WRK-05, §5.2, D93): S3 has no batch PUT, so the S3 Transfer Manager sends the files
 * of a rendition with worker.s3.parallel-puts (32) requests at once, on the CRT client (native code, reused
 * connections). Each file is retried 3 times; one that still fails fails the try (WRK-06's retry rule).
 *
 * <p>It reaches the same S3 as the Worker's plain S3Client: Spring Cloud AWS's credentials and region, and its
 * endpoint and path-style settings (LocalStack on kind and in the tests, nothing on AWS).
 */
@Configuration(proxyBeanMethods = false)
public class TransferConfiguration {

    /** Retries of one file after its first PUT fails (the spec: "each object retried 3 times"). */
    static final int RETRIES = 3;

    @Bean(destroyMethod = "close")
    S3AsyncClient streamUploadClient(AwsCredentialsProvider credentials, AwsRegionProvider region,
            WorkerProperties settings,
            @Value("${spring.cloud.aws.s3.endpoint:${spring.cloud.aws.endpoint:}}") String endpoint,
            @Value("${spring.cloud.aws.s3.path-style-access-enabled:false}") boolean pathStyle) {
        return crtClient(credentials, region, settings.s3().parallelPuts(), endpoint, pathStyle).build();
    }

    static S3CrtAsyncClientBuilder crtClient(AwsCredentialsProvider credentials, AwsRegionProvider region,
            int parallelPuts, String endpoint, boolean pathStyle) {
        S3CrtAsyncClientBuilder builder = S3AsyncClient.crtBuilder().credentialsProvider(credentials)
                .region(region.getRegion()).maxConcurrency(parallelPuts).forcePathStyle(pathStyle)
                .retryConfiguration(retry -> retry.numRetries(RETRIES));
        if (endpoint != null && !endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint));
        }
        return builder;
    }

    @Bean(destroyMethod = "close")
    S3TransferManager streamTransferManager(S3AsyncClient streamUploadClient) {
        return S3TransferManager.builder().s3Client(streamUploadClient).build();
    }
}
