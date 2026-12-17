package com.sparta.hello;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.sparta.platform.jobs.PurgeJob;
import com.sparta.platform.jobs.PurgeRegistration;

/**
 * The scheduled jobs of hello (PLT-07): the sample of how a service registers a purge.
 * The library runs it daily at shared.purge.daily-cron on one pod, in batches, and lists it at
 * GET /actuator/jobs; POST /actuator/jobs/hello.purge-test/run starts it now.
 */
@Configuration(proxyBeanMethods = false)
class HelloJobs {

    /** Deletes pings older than sparta.hello.ping-retention-days (index: V3 hello_ping_created_at_idx). */
    @Bean
    PurgeRegistration helloPurgeTest(@Value("${sparta.hello.ping-retention-days}") int retentionDays) {
        return PurgeJob.register("hello.purge-test", "hello_ping", "created_at", Duration.ofDays(retentionDays), "");
    }
}
