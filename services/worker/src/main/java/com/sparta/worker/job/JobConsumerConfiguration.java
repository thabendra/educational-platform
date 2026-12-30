package com.sparta.worker.job;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.sparta.contracts.events.Channels;
import com.sparta.worker.WorkerProperties;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;

/**
 * The consumer of sparta-jobs (WRK-01). Spring Cloud AWS makes the SQS client from spring.cloud.aws.* (LocalStack on
 * kind); the queue URLs are built like platform-listener's, from the client's region and sparta.aws.account-id.
 */
@Configuration(proxyBeanMethods = false)
class JobConsumerConfiguration {

    private static final Logger log = LoggerFactory.getLogger(JobConsumerConfiguration.class);

    /** {@code https://sqs.eu-west-1.amazonaws.com/000000000000/sparta-jobs} (LocalStack reads it too). */
    static String queueUrl(String region, String accountId, String queue) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalStateException("missing setting sparta.aws.account-id (SPARTA_AWS_ACCOUNT_ID): the "
                    + "Worker builds the URL of " + queue + " from it");
        }
        return "https://sqs." + region + ".amazonaws.com/" + accountId + "/" + queue;
    }

    static String queueUrl(SqsAsyncClient sqs, String accountId, String queue) {
        return queueUrl(sqs.serviceClientConfiguration().region().id(), accountId, queue);
    }

    /** The Java agent (PLT-08) fills the global OpenTelemetry; without it there are no spans. */
    @Bean
    JobTrace jobTrace(ObjectProvider<OpenTelemetry> openTelemetry) {
        return new JobTrace(openTelemetry.getIfAvailable(GlobalOpenTelemetry::get));
    }

    /**
     * The poller; idle (never started) while no {@link JobSteps} bean exists: the steps are joined in WRK-03, and a
     * Worker without them would take every job and fail it. Checked when the beans are made, not with
     * {@code @ConditionalOnBean}, which would depend on the order the bean definitions are read in.
     */
    @Bean
    JobPoller jobPoller(SqsAsyncClient sqs, JobHandler handler, ObjectProvider<JobSteps> steps,
            WorkerProperties settings, MeterRegistry meters, JobTrace trace,
            @Value("${sparta.aws.account-id:}") String accountId) {
        JobPoller poller = new JobPoller(sqs, queueUrl(sqs, accountId, Channels.JOBS), handler,
                Duration.ofSeconds(settings.visibilityHeartbeatSec()), JobPoller.WAIT_TIME, meters, trace);
        if (steps.getIfAvailable() != null) {
            return poller;
        }
        log.atInfo().addKeyValue("event", "worker.idle")
                .log("worker.idle: no job steps yet (WRK-03), sparta-jobs is not read");
        return poller.idle();
    }
}
