package com.sparta.video.watch;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.video.v1.VideoLookupServiceGrpc;
import com.sparta.contracts.video.v1.VideoStatus;
import com.sparta.contracts.video.v1.VideoSummary;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/**
 * VideoLookupService/GetVideoSummary on the whole Video (VID-20: AC-1 to AC-3), as Chat calls it: in-process gRPC, no
 * user metadata.
 */
class VideoSummaryTest extends WatchApiSupport {

    @Autowired
    DataSource dataSource;

    ManagedChannel channel;
    VideoLookupServiceGrpc.VideoLookupServiceBlockingStub chat;

    @BeforeEach
    void open() {
        DeleteApiTest.holdTheLease(sql);
        channel = InProcessChannelBuilder.forName(SERVER).build();
        chat = VideoLookupServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    VideoSummary summary(Object id) {
        return chat.getVideoSummary(IdRequest.newBuilder().setId(id.toString()).build());
    }

    Status.Code refused(Object id) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> summary(id)).getStatus().getCode();
    }

    @Test
    void ac1_anAvailableVideo() {
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        long version = sql.queryForObject("SELECT version FROM videos WHERE id = ?", Long.class, video);

        VideoSummary summary = summary(video);

        assertThat(summary.getId()).isEqualTo(video.toString());
        assertThat(summary.getVendorId()).isEqualTo(vendor.toString());
        assertThat(summary.getStatus()).isEqualTo(VideoStatus.AVAILABLE);
        assertThat(summary.getTitle()).isEqualTo("Intro");
        assertThat(summary.getThumbnailUrl()).startsWith("http").endsWith("/thumbnails/" + video + "/1.jpg");
        assertThat(summary.getVersion()).isEqualTo(version);
    }

    @Test
    void ac2_anUnknownId_orNoUuid_isNotFound() {
        assertThat(refused(UUID.randomUUID())).isEqualTo(Status.Code.NOT_FOUND);
        assertThat(refused("nope")).isEqualTo(Status.Code.NOT_FOUND);
        assertThat(refused("")).isEqualTo(Status.Code.NOT_FOUND);
    }

    @Test
    void ac3_aVideoDeletedAMomentAgo_isDeleting() {
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        assertThat(summary(video).getStatus()).isEqualTo(VideoStatus.AVAILABLE);

        given().port(port).contentType("application/json").header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-User-Id", vendor.toString()).header("X-Role", "VENDOR")
                .body("{\"reportToSuperAdmin\":false}").post("/v1/videos/" + video + "/delete").then().statusCode(202);

        assertThat(summary(video).getStatus()).isEqualTo(VideoStatus.DELETING);
    }

    @Test
    void everyOtherStatus_asItIs_andNoCardImageWhilePreparing() {
        UUID vendor = vendor();
        UUID preparing = video(vendor, "PREPARING");
        assertThat(summary(preparing).getStatus()).isEqualTo(VideoStatus.PREPARING);
        assertThat(summary(preparing).getThumbnailUrl()).isEmpty();
        for (String status : List.of("UPLOADING", "REJECTED", "DELETING", "DELETE_FAILED", "DELETED")) {
            assertThat(summary(video(vendor, status)).getStatus()).as(status).isEqualTo(VideoStatus.valueOf(status));
        }
    }

    @Test
    void anEndedUpload_isNotFound() {
        assertThat(refused(video(vendor(), "UPLOAD_ENDED"))).isEqualTo(Status.Code.NOT_FOUND);
    }

    @Test
    void aSlowDatabase_isCutAt500ms_andAnswersUnavailable() throws Exception {
        UUID video = video(vendor(), "AVAILABLE");
        try (Connection other = dataSource.getConnection(); Statement lock = other.createStatement()) {
            other.setAutoCommit(false);
            lock.execute("LOCK TABLE videos IN ACCESS EXCLUSIVE MODE");   // the query waits behind it
            long start = System.nanoTime();
            assertThat(refused(video)).isEqualTo(Status.Code.UNAVAILABLE);
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertThat(millis).as("cut at 500 ms, inside Chat's 1 s").isBetween(400L, 950L);
            other.rollback();
        }
        assertThat(summary(video).getStatus()).isEqualTo(VideoStatus.AVAILABLE);
    }
}
