package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.sparta.contracts.common.v1.IdsRequest;
import com.sparta.contracts.video.v1.VendorStats;
import com.sparta.contracts.video.v1.VideoServiceGrpc;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/** VideoService/GetVendorStats on the whole Video (VID-21: AC-1 to AC-3), as GraphQL's DataLoader calls it. */
class VendorStatsTest extends WatchApiSupport {

    @Autowired
    DataSource dataSource;

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    List<VendorStats> stats(String role, List<String> ids) {
        VideoServiceGrpc.VideoServiceBlockingStub stub = role == null ? VideoServiceGrpc.newBlockingStub(channel)
                : as(UUID.randomUUID(), role, channel);
        return stub.getVendorStats(IdsRequest.newBuilder().addAllIds(ids).build()).getItemsList();
    }

    Status.Code refused(String role, List<String> ids) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> stats(role, ids)).getStatus().getCode();
    }

    @Test
    void ac1_availableAndPreparingCount_theRestDoesNot() {
        UUID vendor = vendor();   // 42 subscribers in the copy
        for (String status : List.of("AVAILABLE", "AVAILABLE", "PREPARING", "DELETED", "REJECTED", "DELETING",
                "UPLOAD_ENDED", "UPLOADING")) {
            video(vendor, status);
        }

        VendorStats stats = stats("SUPER_ADMIN", List.of(vendor.toString())).getFirst();

        assertThat(stats.getVendorId()).isEqualTo(vendor.toString());
        assertThat(stats.getVideoCount()).isEqualTo(3);
        assertThat(stats.getSubscriberCount()).isEqualTo(42);
    }

    @Test
    void ac2_twentyIds_twentyItemsInTheOrderAsked() {
        List<UUID> vendors = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            UUID vendor = vendor();
            for (int v = 0; v < i % 3; v++) {
                video(vendor, "AVAILABLE");
            }
            vendors.add(vendor);
        }
        Collections.shuffle(vendors);
        List<String> ids = new ArrayList<>(vendors.stream().map(UUID::toString).toList());
        ids.add(5, UUID.randomUUID().toString());   // unknown
        ids.add(9, "nope");                          // no UUID
        ids.add(ids.get(0));                         // asked twice

        List<VendorStats> items = stats("SUPER_ADMIN", ids);

        assertThat(items).extracting(VendorStats::getVendorId).containsExactlyElementsOf(ids);
        assertThat(items.get(5).getVideoCount()).isZero();
        assertThat(items.get(5).getSubscriberCount()).isZero();
        assertThat(items.get(9).getVideoCount()).isZero();
        assertThat(items.getLast()).isEqualTo(items.getFirst());
        for (VendorStats item : items) {
            if (!item.getVendorId().equals("nope") && item != items.get(5)) {
                long expected = sql.queryForObject("SELECT count(*) FROM videos WHERE vendor_id = ?::uuid"
                        + " AND status = 'AVAILABLE'", Long.class, item.getVendorId());
                assertThat(item.getVideoCount()).isEqualTo(expected);
                assertThat(item.getSubscriberCount()).isEqualTo(42);
            }
        }
    }

    @Test
    void ac3_onlyTheSuperAdmin() {
        List<String> ids = List.of(vendor().toString());
        assertThat(refused("CUSTOMER", ids)).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused("VENDOR", ids)).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(null, ids)).isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    @Test
    void aRemovedVendor_stillHasItsCounts_andAnEmptyList_anEmptyReply() {
        UUID removed = vendor();
        video(removed, "PREPARING");
        sql.update("UPDATE vendor_copy SET status = 'DELETED', status_version = status_version + 1,"
                + " subscribers = 7, subs_version = subs_version + 1 WHERE vendor_id = ?", removed);

        VendorStats stats = stats("SUPER_ADMIN", List.of(removed.toString())).getFirst();
        assertThat(stats.getVideoCount()).isEqualTo(1);
        assertThat(stats.getSubscriberCount()).isEqualTo(7);

        assertThat(stats("SUPER_ADMIN", List.of())).isEmpty();
    }

    @Test
    void moreThan100Ids_isFieldInvalid() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            ids.add(UUID.randomUUID().toString());
        }
        assertThat(refused("SUPER_ADMIN", ids)).isEqualTo(Status.Code.INVALID_ARGUMENT);
        ids.removeLast();
        assertThat(stats("SUPER_ADMIN", ids)).hasSize(100);
    }

    @Test
    void aSlowDatabase_isUnavailable() throws Exception {
        List<String> ids = List.of(vendor().toString());
        try (Connection other = dataSource.getConnection(); Statement lock = other.createStatement()) {
            other.setAutoCommit(false);
            lock.execute("LOCK TABLE vendor_copy IN ACCESS EXCLUSIVE MODE");
            long start = System.nanoTime();
            assertThat(refused("SUPER_ADMIN", ids)).isEqualTo(Status.Code.UNAVAILABLE);
            assertThat((System.nanoTime() - start) / 1_000_000).as("cut at 500 ms").isBetween(400L, 950L);
            other.rollback();
        }
        assertThat(stats("SUPER_ADMIN", ids)).hasSize(1);
    }
}
