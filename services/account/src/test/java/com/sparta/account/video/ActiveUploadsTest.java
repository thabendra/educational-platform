package com.sparta.account.video;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.contracts.video.v1.HasActiveUploadResponse;
import com.sparta.contracts.video.v1.VideoLookupServiceGrpc;
import com.sparta.platform.grpc.client.ClientPolicies;
import com.sparta.platform.grpc.client.GrpcClients;

import io.grpc.Status;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * HasActiveUpload through the real client with caller account's policy (client-policies.yaml: 1 s, 2 tries, the
 * breaker), against a stand-in for Video (ACC-07 AC-3, AC-4). Every failure is "no upload" (FAIL_OPEN).
 */
@ExtendWith(OutputCaptureExtension.class)
class ActiveUploadsTest {

    final UUID vendor = UUID.randomUUID();
    final GrpcStub video = GrpcStub.of(VideoLookupServiceGrpc.class);
    final GrpcClients clients = new GrpcClients("account", ClientPolicies.load(), target -> video.channel(),
            new SimpleMeterRegistry());
    final ActiveUploads uploads = new ActiveUploads(clients);

    @AfterEach
    void close() {
        clients.close();
        video.close();
    }

    @Test
    void ac3_anUploadInUploadingIsActive_andTheRequestNamesTheVendor() {
        video.answer(VideoLookupServiceGrpc.getHasActiveUploadMethod(), request -> HasActiveUploadResponse.newBuilder()
                .setActive(true).setUploadId(UUID.randomUUID().toString()).build());

        assertThat(uploads.uploading(vendor)).isTrue();
        assertThat(video.requests(VideoLookupServiceGrpc.getHasActiveUploadMethod()))
                .containsExactly(IdRequest.newBuilder().setId(vendor.toString()).build());
    }

    @Test
    void noUploadIsNotActive() {
        video.answer(VideoLookupServiceGrpc.getHasActiveUploadMethod(),
                request -> HasActiveUploadResponse.newBuilder().setActive(false).build());
        assertThat(uploads.uploading(vendor)).isFalse();
    }

    @Test
    void ac4_aVideoThatTakesLongerThanOneSecondFailsOpenWithAWarning(CapturedOutput output) {
        video.answer(VideoLookupServiceGrpc.getHasActiveUploadMethod(),
                request -> HasActiveUploadResponse.newBuilder().setActive(true).build());
        video.delay(VideoLookupServiceGrpc.getHasActiveUploadMethod(), Duration.ofMillis(1500));

        long start = System.nanoTime();
        assertThat(uploads.uploading(vendor)).isFalse();
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(ms).as("the 1 s deadline, not the stub's 1.5 s").isLessThan(1400);
        assertThat(output.getAll()).contains("upload_check.failed_open").contains("DEADLINE_EXCEEDED")
                .contains(vendor.toString());
    }

    @Test
    void aVideoThatIsDownFailsOpenAfterItsSecondTry(CapturedOutput output) {
        video.fail(VideoLookupServiceGrpc.getHasActiveUploadMethod(), Status.Code.UNAVAILABLE);

        assertThat(uploads.uploading(vendor)).isFalse();
        assertThat(video.calls(VideoLookupServiceGrpc.getHasActiveUploadMethod())).hasSize(2);
        assertThat(output.getAll()).contains("upload_check.failed_open").contains("UNAVAILABLE");
    }

    @Test
    void aVideoThatIsUpAgainAnswersOnTheRetry() {
        video.failNext(VideoLookupServiceGrpc.getHasActiveUploadMethod(), Status.Code.UNAVAILABLE, 1)
                .answer(VideoLookupServiceGrpc.getHasActiveUploadMethod(),
                        request -> HasActiveUploadResponse.newBuilder().setActive(true).build());
        assertThat(uploads.uploading(vendor)).isTrue();
    }

    @Test
    void anyOtherErrorFailsOpenToo_D22a() {
        video.fail(VideoLookupServiceGrpc.getHasActiveUploadMethod(), Status.Code.INTERNAL);
        assertThat(uploads.uploading(vendor)).isFalse();
    }

    @Test
    void aVideoThatDoesNotHaveTheMethodYetFailsOpen() {   // the stub answers UNIMPLEMENTED until programmed
        assertThat(uploads.uploading(vendor)).isFalse();
    }
}
