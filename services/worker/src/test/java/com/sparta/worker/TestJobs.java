package com.sparta.worker;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import com.sparta.worker.job.JobHandler;

/** A job handler that does nothing, for the Spring tests that don't run jobs. */
@TestConfiguration(proxyBeanMethods = false)
public class TestJobs {

    @Bean
    JobHandler jobHandler() {
        return job -> { };
    }
}
