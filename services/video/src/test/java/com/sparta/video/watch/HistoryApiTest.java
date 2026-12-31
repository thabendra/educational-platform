package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sparta.contracts.common.v1.Empty;
import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.video.v1.HistoryEntry;
import com.sparta.contracts.video.v1.HistoryPage;
import com.sparta.contracts.video.v1.HistoryRequest;
import com.sparta.contracts.video.v1.SavePositionRequest;
import com.sparta.contracts.video.v1.VideoServiceGrpc.VideoServiceBlockingStub;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/**
 * Resume positions and the History list through gRPC on the whole Video (VID-11, AC-1 to AC-10): saves as the player
 * sends them, stream_start in Redis as VID-10 leaves it.
 */
class HistoryApiTest extends WatchApiSupport {

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    VideoServiceBlockingStub customer(UUID id) {
        return as(id, "CUSTOMER", channel);
    }

    static SavePositionRequest save(UUID video, int position, int played, boolean ended) {
        return SavePositionRequest.newBuilder().setVideoId(video.toString()).setPositionSec(position)
                .setPlayedSec(played).setEnded(ended).build();
    }

    static IdRequest id(UUID video) {
        return IdRequest.newBuilder().setId(video.toString()).build();
    }

    static HistoryRequest list(String search, boolean continueWatching, String after) {
        return HistoryRequest.newBuilder().setSearch(search).setContinueWatching(continueWatching)
                .setPage(PageRequest.newBuilder().setAfter(after)).build();
    }

    void started(UUID customer, UUID video, long secondsAgo) {
        redis.opsForValue().set(StreamViewers.startKey(customer, video),
                Long.toString(System.currentTimeMillis() - secondsAgo * 1000));
    }

    void lastWatched(UUID customer, UUID video, Instant at, int played) {
        sql.update("UPDATE watch_history SET last_watched_at = ?, played_s = ?, version = version + 1"
                + " WHERE user_id = ? AND video_id = ?", Timestamp.from(at), played, customer, video);
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }

    @Test
    void ac1_aSaveOnTheLaptopResumesOnThePhone() {
        UUID video = video(vendor(), "AVAILABLE");
        UUID kim = UUID.randomUUID();
        double saves = meters.counter("video.position.saves").count();
        assertThat(customer(kim).savePosition(save(video, 120, 0, false)).getSaved()).isTrue();
        assertThat(customer(kim).getWatchVideo(id(video)).getResumePositionSec()).isEqualTo(120);   // another device
        assertThat(meters.counter("video.position.saves").count() - saves).isEqualTo(1);

        customer(kim).savePosition(save(video, 200, 0, false));
        customer(kim).savePosition(save(video, 150, 0, false));   // the newest save wins
        assertThat(customer(kim).getWatchVideo(id(video)).getResumePositionSec()).isEqualTo(150);
        assertThat(customer(UUID.randomUUID()).getWatchVideo(id(video)).hasResumePositionSec()).isFalse();
    }

    @Test
    void ac2_endedLeavesNoPosition_andTheWatchedLabel() {
        UUID video = video(vendor(), "AVAILABLE");
        UUID kim = UUID.randomUUID();
        customer(kim).savePosition(save(video, 3540, 3540, true));
        assertThat(customer(kim).getWatchVideo(id(video)).hasResumePositionSec()).isFalse();
        HistoryEntry entry = customer(kim).listHistory(list("", false, "")).getItems(0);
        assertThat(entry.getFinished()).isTrue();
        assertThat(entry.hasResumePositionSec()).isFalse();
    }

    @Test
    void ac3_after8DaysNoResumePoint_andNotInContinueWatching() {
        UUID video = video(vendor(), "AVAILABLE");
        UUID kim = UUID.randomUUID();
        customer(kim).savePosition(save(video, 300, 0, false));
        assertThat(customer(kim).listHistory(list("", true, "")).getItemsCount()).isEqualTo(1);
        lastWatched(kim, video, Instant.now().minusSeconds(8 * 86_400L), 300);
        assertThat(customer(kim).getWatchVideo(id(video)).hasResumePositionSec()).isFalse();
        assertThat(customer(kim).getWatchVideo(id(video)).getPlayedSec()).isZero();
        assertThat(customer(kim).listHistory(list("", true, "")).getItemsCount()).isZero();
    }

    @Test
    void ac4_ac6_searchAndOnlyAvailableVideos() {
        UUID kim = UUID.randomUUID();
        UUID vendor = vendor();
        UUID kept = video(vendor, "AVAILABLE");
        sql.update("UPDATE videos SET title = 'Java basics', version = version + 1 WHERE id = ?", kept);
        UUID other = video(vendor, "AVAILABLE");
        UUID deleted = video(vendor, "AVAILABLE");
        for (UUID video : List.of(kept, other, deleted)) {
            customer(kim).savePosition(save(video, 10, 0, false));
        }
        sql.update("UPDATE videos SET status = 'DELETED', version = version + 1 WHERE id = ?", deleted);

        assertThat(customer(kim).listHistory(list("JAVA", false, "")).getItemsList())
                .extracting(e -> e.getVideo().getId()).containsExactly(kept.toString());
        assertThat(customer(kim).listHistory(list("kim films", false, "")).getItemsList())
                .as("the channel's name").hasSize(2);
        HistoryPage all = customer(kim).listHistory(list("", false, ""));
        assertThat(all.getItemsList()).extracting(e -> e.getVideo().getId()).as("AC-6")
                .doesNotContain(deleted.toString()).hasSize(2);
        var card = all.getItems(0).getVideo();
        assertThat(card.getChannelName()).isEqualTo("Kim Films");
        assertThat(card.getChannelId()).isEqualTo(vendor.toString());
        assertThat(card.getThumbnailUrl()).startsWith("https://media.sparta.example/thumbnails/");
        assertThat(card.getDurationSec()).isEqualTo(3540);
        assertThat(all.getItems(0).getResumePositionSec()).isEqualTo(10);
        assertThat(refused(() -> customer(kim).listHistory(list("x".repeat(101), false, ""))))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void ac5_clearAll_resumedVideosStartAt0_viewsStay() {
        UUID kim = UUID.randomUUID();
        UUID a = video(vendor(), "AVAILABLE");
        UUID b = video(vendor(), "AVAILABLE");
        customer(kim).savePosition(save(a, 10, 0, false));
        customer(kim).savePosition(save(b, 20, 0, false));
        assertThat(customer(kim).removeHistoryEntry(id(a)).getRemoved()).isEqualTo(1);
        assertThat(customer(kim).removeHistoryEntry(id(a)).getRemoved()).isZero();
        customer(kim).savePosition(save(a, 10, 0, false));
        assertThat(customer(kim).clearHistory(Empty.getDefaultInstance()).getRemoved()).isEqualTo(2);
        assertThat(customer(kim).listHistory(list("", false, "")).getItemsCount()).isZero();
        assertThat(customer(kim).getWatchVideo(id(a)).hasResumePositionSec()).isFalse();
        assertThat(customer(kim).getWatchVideo(id(b)).getViewCount()).as("views stay").isEqualTo(9);
    }

    @Test
    void ac7_40EntriesPageAs15_15_10_withSignedCursors() {
        UUID kim = UUID.randomUUID();
        UUID vendor = vendor();
        for (int i = 0; i < 40; i++) {
            UUID video = video(vendor, "AVAILABLE");
            customer(kim).savePosition(save(video, 10, 0, false));
            lastWatched(kim, video, Instant.now().minusSeconds(100L * i), 0);
        }
        List<Integer> sizes = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        String after = "";
        HistoryPage page;
        do {
            page = customer(kim).listHistory(list("", false, after));
            sizes.add(page.getItemsCount());
            page.getItemsList().forEach(e -> seen.add(e.getVideo().getId()));
            after = page.getPageInfo().getEndCursor();
        } while (page.getPageInfo().getHasNextPage());
        assertThat(sizes).containsExactly(15, 15, 10);
        assertThat(new HashSet<>(seen)).hasSize(40);

        String cursor = customer(kim).listHistory(list("", false, "")).getPageInfo().getEndCursor();
        assertThat(refused(() -> customer(kim).listHistory(list("", true, cursor))))
                .as("a cursor of another filter").isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer(kim).listHistory(list("", false, cursor + "x"))))
                .as("a changed cursor").isEqualTo(Status.Code.INVALID_ARGUMENT);
        HistoryRequest many = HistoryRequest.newBuilder().setPage(PageRequest.newBuilder().setFirst(40)).build();
        assertThat(customer(kim).listHistory(many).getItemsCount()).as("capped at 15").isEqualTo(15);
    }

    @Test
    void ac8_yesterdays20MinutesThen5More() {
        UUID video = video(vendor(), "AVAILABLE");
        UUID kim = UUID.randomUUID();
        customer(kim).savePosition(save(video, 1200, 0, false));
        lastWatched(kim, video, Instant.now().minusSeconds(86_400), 1200);
        assertThat(customer(kim).getWatchVideo(id(video)).getPlayedSec()).as("on opening").isEqualTo(1200);

        started(kim, video, 300);   // today's stream access, 5 minutes ago
        customer(kim).savePosition(save(video, 1500, 1500, false));
        assertThat(customer(kim).getWatchVideo(id(video)).getPlayedSec()).isEqualTo(1500);
    }

    @Test
    void ac9_ac10_noMoreThanTheTimeThatPassed_andARepeatCountsOnce() {
        UUID video = video(vendor(), "AVAILABLE");
        UUID kim = UUID.randomUUID();
        started(kim, video, 3600);
        customer(kim).savePosition(save(video, 100, 0, false));
        lastWatched(kim, video, Instant.now().minusSeconds(10), 100);

        customer(kim).savePosition(save(video, 110, 700, false));   // claims 10 more minutes
        int played = customer(kim).getWatchVideo(id(video)).getPlayedSec();
        assertThat(played).isBetween(109, 112);
        assertThat(customer(kim).getWatchVideo(id(video)).getResumePositionSec()).isEqualTo(110);
        customer(kim).savePosition(save(video, 110, 700, false));   // sent twice
        assertThat(customer(kim).getWatchVideo(id(video)).getPlayedSec()).isBetween(played, played + 1);

        UUID noStart = video(vendor(), "AVAILABLE");
        customer(kim).savePosition(save(noStart, 60, 60, false));
        assertThat(customer(kim).getWatchVideo(id(noStart)).getPlayedSec()).as("no stream_start: 0").isZero();
        assertThat(customer(kim).getWatchVideo(id(noStart)).getResumePositionSec()).isEqualTo(60);
    }

    @Test
    void onlyACustomer_onlyAnAvailableVideo_andTheInputRules() {
        UUID video = video(vendor(), "AVAILABLE");
        UUID user = UUID.randomUUID();
        for (String role : List.of("VENDOR", "SUPER_ADMIN")) {
            assertThat(refused(() -> as(user, role, channel).savePosition(save(video, 1, 0, false)))).as(role)
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> as(user, role, channel).listHistory(list("", false, ""))))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> as(user, role, channel).clearHistory(Empty.getDefaultInstance())))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> com.sparta.contracts.video.v1.VideoServiceGrpc.newBlockingStub(channel)
                .savePosition(save(video, 1, 0, false)))).isEqualTo(Status.Code.UNAUTHENTICATED);

        UUID preparing = video(vendor(), "PREPARING");
        assertThat(refused(() -> customer(user).savePosition(save(preparing, 1, 0, false))))
                .isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(refused(() -> customer(user).savePosition(save(UUID.randomUUID(), 1, 0, false))))
                .isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(refused(() -> customer(user).savePosition(save(video, 3541, 0, false))))
                .as("past the end").isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer(user).savePosition(save(video, -1, 0, false))))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer(user).savePosition(save(video, 1, -1, false))))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer(user).savePosition(SavePositionRequest.newBuilder().setVideoId("nope")
                .build()))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer(user).removeHistoryEntry(IdRequest.newBuilder().setId("nope").build())))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(sql.queryForObject("SELECT count(*) FROM watch_history WHERE user_id = ?", Long.class, user))
                .as("nothing saved").isZero();

        UUID vendor = vendor();
        UUID own = video(vendor, "AVAILABLE");
        var asVendor = as(vendor, "VENDOR", channel).getWatchVideo(id(own));
        assertThat(asVendor.hasResumePositionSec()).isFalse();
        assertThat(asVendor.getPlayedSec()).isZero();
    }
}
