package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sparta.contracts.common.v1.OffsetPageRequest;
import com.sparta.contracts.video.v1.ReportedDeleteReason;
import com.sparta.contracts.video.v1.ReportedDeleteReasonPage;
import com.sparta.contracts.video.v1.VideoServiceGrpc;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/**
 * VideoService/ListReportedDeleteReasons on the whole Video (VID-23: AC-1, AC-2), as GraphQL calls it for the Super
 * Admin. Other tests' reported deletes share the table, so each test puts its own rows after the newest one there:
 * page 1 first.
 */
class ReportedReasonsTest extends WatchApiSupport {

    static final UUID ADMIN = UUID.randomUUID();

    ManagedChannel channel;
    final DeleteApiTest rest = new DeleteApiTest();
    /** The newest reported delete before the test, or now: the test's rows go after it. */
    java.sql.Timestamp base;

    @BeforeEach
    void open() {
        DeleteApiTest.holdTheLease(sql);
        channel = InProcessChannelBuilder.forName(SERVER).build();
        base = sql.queryForObject("SELECT greatest(now(), max(deleted_at)) FROM videos WHERE delete_reported",
                java.sql.Timestamp.class);
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    ReportedDeleteReasonPage list(UUID user, String role, int page, int size) {
        VideoServiceGrpc.VideoServiceBlockingStub stub = user == null ? VideoServiceGrpc.newBlockingStub(channel)
                : as(user, role, channel);
        return stub.listReportedDeleteReasons(OffsetPageRequest.newBuilder().setPage(page).setPageSize(size).build());
    }

    ReportedDeleteReasonPage firstPage() {
        return list(ADMIN, "SUPER_ADMIN", 1, 0);
    }

    /** A deleted video of {@code vendor}, {@code title}, deleted {@code hoursAhead} after the base; reported or not. */
    UUID deleted(UUID vendor, String title, String status, String reason, boolean reported, int hoursAhead) {
        UUID video = video(vendor, "AVAILABLE");
        sql.update("UPDATE videos SET title = ?, status = ?, delete_reason = ?, delete_reported = ?,"
                + " deleted_at = ?::timestamptz + make_interval(hours => ?), version = version + 1 WHERE id = ?", title,
                status, reason, reported, base, hoursAhead, video);
        return video;
    }

    Status.Code refused(UUID user, String role, int page, int size) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> list(user, role, page, size)).getStatus()
                .getCode();
    }

    @Test
    void ac1_onlyTheReportedOne_withVendorTitleReasonAndDate() {
        UUID vendor = vendor();   // Kim Films
        UUID reported = video(vendor, "AVAILABLE");
        UUID quiet = video(vendor, "AVAILABLE");
        sql.update("UPDATE videos SET title = ?, version = version + 1 WHERE id = ?", "Reported " + reported,
                reported);
        sql.update("UPDATE videos SET title = ?, version = version + 1 WHERE id = ?", "Quiet " + quiet, quiet);
        rest.port = port;
        rest.delete(vendor, "VENDOR", reported, DeleteApiTest.body("Outdated: a new series replaces it", true))
                .then().statusCode(202);
        rest.delete(vendor, "VENDOR", quiet, DeleteApiTest.body("Only I should know", false)).then().statusCode(202);
        sql.update("UPDATE videos SET deleted_at = ?::timestamptz + interval '1 hour', version = version + 1"
                + " WHERE id IN (?, ?)", base, reported, quiet);

        List<ReportedDeleteReason> items = firstPage().getItemsList();

        ReportedDeleteReason first = items.getFirst();
        assertThat(first.getVendorName()).isEqualTo("Kim Films");
        assertThat(first.getVideoTitle()).isEqualTo("Reported " + reported);
        assertThat(first.getReason()).isEqualTo("Outdated: a new series replaces it");
        assertThat(first.getDeletedAt().getSeconds()).isEqualTo(sql.queryForObject(
                "SELECT floor(extract(epoch FROM deleted_at))::bigint FROM videos WHERE id = ?", Long.class, reported));
        assertThat(items).extracting(ReportedDeleteReason::getVideoTitle).doesNotContain("Quiet " + quiet);
        assertThat(items).extracting(ReportedDeleteReason::getReason).doesNotContain("Only I should know");
    }

    @Test
    void newestFirst_anyDeleteStatus_aRemovedVendorsName_andNotChannelRemoved() {
        UUID vendor = vendor();
        UUID removed = vendor();
        sql.update("UPDATE vendor_copy SET channel_name = 'Gone Studio' WHERE vendor_id = ?", removed);
        deleted(vendor, "Older", "DELETED", "Old news", true, 1);
        deleted(vendor, "Failing", "DELETE_FAILED", "Still trying", true, 2);
        deleted(vendor, "Going", "DELETING", "Just now", true, 3);
        deleted(removed, "Of a removed channel", "DELETED", "Closing down", true, 4);
        deleted(vendor, "Removed with the channel", "DELETING", "Channel removed", false, 5);
        sql.update("UPDATE vendor_copy SET status = 'DELETED', status_version = status_version + 1"
                + " WHERE vendor_id = ?", removed);

        List<ReportedDeleteReason> items = firstPage().getItemsList().subList(0, 4);

        assertThat(items).extracting(ReportedDeleteReason::getVideoTitle)
                .containsExactly("Of a removed channel", "Going", "Failing", "Older");
        assertThat(items.getFirst().getVendorName()).isEqualTo("Gone Studio");
        assertThat(firstPage().getItemsList()).extracting(ReportedDeleteReason::getVideoTitle)
                .doesNotContain("Removed with the channel");
    }

    @Test
    void theDefaultPageOf20_thePageInfo_andAPagePastTheEnd() {
        UUID vendor = vendor();
        for (int i = 0; i < 21; i++) {
            deleted(vendor, "Bulk " + i, "DELETED", "Reason " + i, true, 1 + i);
        }

        ReportedDeleteReasonPage page = firstPage();

        assertThat(page.getItemsList()).hasSize(20);
        assertThat(page.getItems(0).getVideoTitle()).isEqualTo("Bulk 20");
        assertThat(page.getPageInfo().getPage()).isEqualTo(1);
        assertThat(page.getPageInfo().getPageSize()).isEqualTo(20);
        int total = sql.queryForObject("SELECT count(*) FROM videos WHERE delete_reported", Integer.class);
        assertThat(page.getPageInfo().getTotalItems()).isEqualTo(total);
        assertThat(page.getPageInfo().getTotalPages()).isEqualTo((total + 19) / 20);

        ReportedDeleteReasonPage second = list(ADMIN, "SUPER_ADMIN", 2, 5);
        assertThat(second.getItemsList()).extracting(ReportedDeleteReason::getVideoTitle)
                .containsExactly("Bulk 15", "Bulk 14", "Bulk 13", "Bulk 12", "Bulk 11");
        assertThat(list(ADMIN, "SUPER_ADMIN", 100_000, 100).getItemsList()).isEmpty();
    }

    @Test
    void ac2_onlyTheSuperAdmin_andBadPaging() {
        assertThat(refused(UUID.randomUUID(), "VENDOR", 1, 0)).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(UUID.randomUUID(), "CUSTOMER", 1, 0)).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(null, null, 1, 0)).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(refused(ADMIN, "SUPER_ADMIN", -1, 0)).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(ADMIN, "SUPER_ADMIN", 1, 101)).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(ADMIN, "SUPER_ADMIN", 1, -1)).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
}
