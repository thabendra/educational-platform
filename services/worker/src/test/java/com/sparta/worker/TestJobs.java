package com.sparta.worker;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import com.sparta.worker.job.JobSteps;

/**
 * A stand-in for the step pipeline (WRK-03 builds it) for the Spring tests, which run no job. The result is the real
 * one (WRK-06's SqsResultReporter).
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestJobs {

    @Bean
    JobSteps jobSteps() {
        return workspace -> { };
    }
}
