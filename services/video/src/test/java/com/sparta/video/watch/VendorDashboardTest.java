package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sparta.contracts.common.v1.Empty;
import com.sparta.contracts.video.v1.MyVideo;
import com.sparta.contracts.video.v1.VendorDashboard;
import com.sparta.contracts.video.v1.VideoServiceGrpc;
import com.sparta.contracts.video.v1.VideoStatus;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/** VideoService/GetVendorDashboard on the whole Video (VID-09: AC-1 to AC-3), as GraphQL calls it for a vendor. */
class VendorDashboardTest extends WatchApiSupport {

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    VendorDashboard dashboard(UUID user, String role) {
        VideoServiceGrpc.VideoServiceBlockingStub stub = user == null ? VideoServiceGrpc.newBlockingStub(channel)
                : as(user, role, channel);
        return stub.getVendorDashboard(Empty.getDefaultInstance());
    }

    /** A video with these counts (video() gives 9 views and 4 likes). */
    UUID video(UUID vendor, String status, long views, long likes) {
        UUID id = video(vendor, status);
        sql.update("UPDATE videos SET view_count = ?, like_count = ?, version = version + 1 WHERE id = ?", views,
                likes, id);
        return id;
    }

    Status.Code refused(UUID user, String role) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> dashboard(user, role)).getStatus().getCode();
    }

    @Test
    void ac1_countsByStatus_viewsAndLikesOfAvailableOnly() {
        UUID vendor = vendor();   // 42 subscribers
        video(vendor, "AVAILABLE", 100, 10);
        video(vendor, "AVAILABLE", 50, 5);
        video(vendor, "PREPARING", 0, 0);
        video(vendor, "DELETE_FAILED", 900, 90);
        video(vendor, "DELETED", 800, 80);
        video(vendor, "REJECTED", 0, 0);
        video(vendor, "DELETING", 700, 70);
        video(vendor(), "AVAILABLE", 5_000, 500);   // another vendor's

        VendorDashboard dashboard = dashboard(vendor, "VENDOR");

        assertThat(dashboard.getSubscriberCount()).isEqualTo(42);
        assertThat(dashboard.getAvailableCount()).isEqualTo(2);
        assertThat(dashboard.getPreparingCount()).isEqualTo(1);
        assertThat(dashboard.getDeleteFailedCount()).isEqualTo(1);
        assertThat(dashboard.getTotalViews()).isEqualTo(150);
        assertThat(dashboard.getTotalLikes()).isEqualTo(15);
    }

    @Test
    void ac2_theTop5ByViews_highestFirst() {
        UUID vendor = vendor();
        long[] views = {30, 700, 5, 700, 90, 400, 1};
        for (long v : views) {
            video(vendor, "AVAILABLE", v, v / 10);
        }
        video(vendor, "DELETED", 99_999, 1);

        List<MyVideo> top = dashboard(vendor, "VENDOR").getTopVideosList();

        assertThat(top).extracting(MyVideo::getViewCount).containsExactly(700L, 700L, 400L, 90L, 30L);
        assertThat(top.get(0).getId()).as("a tie: the id first").isLessThan(top.get(1).getId());
        MyVideo first = top.getFirst();
        assertThat(first.getStatus()).isEqualTo(VideoStatus.AVAILABLE);
        assertThat(first.getLikeCount()).isEqualTo(70);
        assertThat(first.getTitle()).isEqualTo("Intro");
        assertThat(first.getThumbnailUrl()).startsWith("http").endsWith("/thumbnails/" + first.getId() + "/1.jpg");
        assertThat(first.getDescription()).isEqualTo("About it");
    }

    @Test
    void ac3_aNewVendor_allZeros() {
        UUID copied = vendor();
        sql.update("UPDATE vendor_copy SET subscribers = 0, subs_version = subs_version + 1 WHERE vendor_id = ?",
                copied);
        for (UUID vendor : List.of(copied, UUID.randomUUID())) {   // copied, and not even copied yet
            VendorDashboard dashboard = dashboard(vendor, "VENDOR");
            assertThat(dashboard.getSubscriberCount()).isZero();
            assertThat(dashboard.getAvailableCount()).isZero();
            assertThat(dashboard.getPreparingCount()).isZero();
            assertThat(dashboard.getDeleteFailedCount()).isZero();
            assertThat(dashboard.getTotalViews()).isZero();
            assertThat(dashboard.getTotalLikes()).isZero();
            assertThat(dashboard.getTopVideosList()).isEmpty();
        }
    }

    @Test
    void onlyAVendor() {
        assertThat(refused(UUID.randomUUID(), "CUSTOMER")).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(UUID.randomUUID(), "SUPER_ADMIN")).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(null, null)).isEqualTo(Status.Code.UNAUTHENTICATED);
    }
}
