package com.sparta.worker;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.context.ApplicationContext;

import com.sparta.worker.job.JobPoller;
import com.sparta.worker.job.JobSteps;

/**
 * The Worker as it is deployed until WRK-03 joins the job steps: no {@link JobSteps} bean. It still starts, ready and
 * live (the kind smoke deploys it), and its poller stays idle: sparta-jobs is not read, so no job is taken and failed.
 * {@link WorkerApplicationTest} has the steps, and its poller runs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class WorkerWithoutStepsTest {

    @LocalManagementPort
    int managementPort;

    @Autowired
    ApplicationContext context;

    @Test
    void startsReadyAndLiveWithoutJobSteps() {
        assertThat(context.getBeanNamesForType(JobSteps.class)).isEmpty();
        given().port(managementPort).get("/actuator/health/readiness").then().statusCode(200)
                .body("status", equalTo("UP"));
        given().port(managementPort).get("/actuator/health/liveness").then().statusCode(200);
    }

    @Test
    void thePollerIsIdleAndSaysSo(CapturedOutput output) {
        JobPoller poller = context.getBean(JobPoller.class);

        assertThat(poller.isAutoStartup()).isFalse();
        assertThat(poller.isRunning()).isFalse();
        assertThat(output.getAll()).contains("worker.idle");
    }
}
