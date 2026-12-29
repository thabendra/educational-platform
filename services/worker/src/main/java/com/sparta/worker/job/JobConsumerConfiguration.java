package com.sparta.worker.job;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.sparta.contracts.events.Channels;
import com.sparta.worker.WorkerProperties;

import io.micrometer.core.instrument.MeterRegistry;

import software.amazon.awssdk.services.sqs.SqsAsyncClient;

/**
 * The consumer of sparta-jobs (WRK-01). Spring Cloud AWS makes the SQS client from spring.cloud.aws.* (LocalStack on
 * kind); the queue URL is built like platform-listener's, from the client's region and sparta.aws.account-id.
 */
@Configuration(proxyBeanMethods = false)
class JobConsumerConfiguration {

    /** {@code https://sqs.eu-west-1.amazonaws.com/000000000000/sparta-jobs} (LocalStack reads it too). */
    static String queueUrl(String region, String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalStateException("missing setting sparta.aws.account-id (SPARTA_AWS_ACCOUNT_ID): the "
                    + "Worker builds the URL of " + Channels.JOBS + " from it");
        }
        return "https://sqs." + region + ".amazonaws.com/" + accountId + "/" + Channels.JOBS;
    }

    /**
     * @param graceSec sparta.service.shutdown-grace-sec: stopping waits at most this long for the running job to let
     *                 its message go, within the pod's termination grace period
     */
    @Bean
    JobPoller jobPoller(SqsAsyncClient sqs, JobHandler handler, WorkerProperties settings, MeterRegistry meters,
            @Value("${sparta.aws.account-id:}") String accountId,
            @Value("${sparta.service.shutdown-grace-sec}") int graceSec) {
        return new JobPoller(sqs, queueUrl(sqs.serviceClientConfiguration().region().id(), accountId), handler,
                Duration.ofSeconds(settings.visibilityHeartbeatSec()), Duration.ofSeconds(graceSec), meters);
    }
}
