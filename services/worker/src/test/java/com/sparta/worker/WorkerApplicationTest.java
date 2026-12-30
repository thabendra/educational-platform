package com.sparta.worker;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

import com.sparta.worker.job.JobPoller;
import com.sparta.worker.thumbnail.Thumbnail;

import software.amazon.awssdk.transfer.s3.S3TransferManager;

/**
 * The Worker starts from the template without a database, Redis or an API (WRK-01): one web server, the management
 * port, for the probes; the worker.* settings are the catalogue's.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestJobs.class)
class WorkerApplicationTest {

    @LocalManagementPort
    int managementPort;

    @Autowired
    ApplicationContext context;

    @Autowired
    WorkerProperties settings;

    @Test
    void startsAndIsReadyAndLive() {
        given().port(managementPort).get("/actuator/health/readiness").then().statusCode(200)
                .body("status", equalTo("UP"));
        given().port(managementPort).get("/actuator/health/liveness").then().statusCode(200);
    }

    @Test
    void itHasNoDatabase() {
        assertThat(context.getBeanNamesForType(DataSource.class)).isEmpty();
    }

    @Test
    void theJobConsumerRuns() {
        assertThat(context.getBean(JobPoller.class).isRunning()).isTrue();
    }

    @Test
    void theThumbnailStepGetsVideosUploadLimit() {
        assertThat(context.getBean(Thumbnail.class)).isNotNull();
        assertThat(context.getEnvironment().getProperty("sparta.video.upload.thumbnail-max-bytes"))
                .isEqualTo("2097152");
    }

    @Test
    void theStreamUploadHasItsTransferManager() {
        assertThat(context.getBean(S3TransferManager.class)).isNotNull();
    }

    @Test
    void theJobSettingsAreTheCataloguesDefaults() {
        assertThat(settings).isEqualTo(new WorkerProperties(1, 300, 3,
                new WorkerProperties.S3("sparta-raw", "sparta-media", 32),
                new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240), List.of(5000, 2800, 1400, 800, 400)),
                new WorkerProperties.Thumbnail(1280, 85), new WorkerProperties.Cmaf(4, 2),
                new WorkerProperties.Audio(128), new WorkerProperties.Encode("veryfast", 10)));
    }
}
