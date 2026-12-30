package com.sparta.worker;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Reason;
import com.sparta.worker.job.JobSteps;
import com.sparta.worker.job.ResultReporter;

/**
 * Stand-ins for the steps (WRK-02 to WRK-05) and the result (WRK-06) until those specs are built, for the Spring tests
 * that run no job.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestJobs {

    @Bean
    JobSteps jobSteps() {
        return workspace -> { };
    }

    @Bean
    ResultReporter resultReporter() {
        return new ResultReporter() {
            @Override
            public void done(ProcessVideo job, String metaJson) {
                // no job runs in these tests
            }

            @Override
            public void rejected(ProcessVideo job, Reason reason) {
                // no job runs in these tests
            }

            @Override
            public void failed(ProcessVideo job) {
                // no job runs in these tests
            }
        };
    }
}
