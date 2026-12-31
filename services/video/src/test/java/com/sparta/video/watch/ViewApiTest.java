package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sparta.contracts.video.v1.RecordViewRequest;
import com.sparta.contracts.video.v1.SavePositionRequest;
import com.sparta.contracts.video.v1.VideoServiceGrpc.VideoServiceBlockingStub;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/** View counting through gRPC on the whole Video (VID-12, AC-1 to AC-6), stream_start in Redis as VID-10 leaves it. */
class ViewApiTest extends WatchApiSupport {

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

    /** An AVAILABLE video of {@code minutes}. */
    UUID video(int minutes) {
        UUID video = video(vendor(), "AVAILABLE");
        sql.update("UPDATE videos SET duration_s = ?, view_count = 0, version = version + 1 WHERE id = ?",
                minutes * 60, video);
        return video;
    }

    void started(UUID customer, UUID video, long secondsAgo) {
        redis.opsForValue().set(StreamViewers.startKey(customer, video),
                Long.toString(System.currentTimeMillis() - secondsAgo * 1000));
    }

    boolean report(UUID customer, UUID video, int playedSec) {
        return customer(customer).recordView(RecordViewRequest.newBuilder().setVideoId(video.toString())
                .setPlayedSec(playedSec).build()).getCounted();
    }

    long views(UUID video) {
        return sql.queryForObject("SELECT view_count FROM videos WHERE id = ?", Long.class, video);
    }

    /** A history row as VID-11's saves leave it: {@code played} seconds, last saved {@code secondsAgo}. */
    void watched(UUID customer, UUID video, int played, long secondsAgo) {
        customer(customer).savePosition(SavePositionRequest.newBuilder().setVideoId(video.toString())
                .setPositionSec(played).build());
        sql.update("UPDATE watch_history SET played_s = ?, last_watched_at = ?, version = version + 1"
                + " WHERE user_id = ? AND video_id = ?", played, Timestamp.from(Instant.now().minusSeconds(secondsAgo)),
                customer, video);
    }

    int played(UUID customer, UUID video) {
        return sql.queryForObject("SELECT played_s FROM watch_history WHERE user_id = ? AND video_id = ?",
                Integer.class, customer, video);
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }

    @Test
    void ac1_30MinutesOfA40MinuteVideo_countsOnce() {
        UUID video = video(40);
        UUID kim = UUID.randomUUID();
        started(kim, video, 1800);
        double counted = meters.counter("video.views", "counted", "true").count();
        assertThat(report(kim, video, 1800)).isTrue();
        assertThat(views(video)).isEqualTo(1);
        assertThat(meters.counter("video.views", "counted", "true").count() - counted).isEqualTo(1);
        assertThat(report(kim, video, 1800)).as("the same day").isFalse();
        assertThat(views(video)).isEqualTo(1);
    }

    @Test
    void ac2_30MinutesReported2MinutesAfterTheStreamAccess_doesNotCount() {
        UUID video = video(40);
        UUID kim = UUID.randomUUID();
        started(kim, video, 120);
        double notCounted = meters.counter("video.views", "counted", "false").count();
        assertThat(report(kim, video, 1800)).isFalse();
        assertThat(views(video)).isZero();
        assertThat(report(kim, video, 1799)).as("under three quarters").isFalse();
        UUID noStart = video(40);
        assertThat(report(kim, noStart, 1800)).as("no stream access").isFalse();
        assertThat(meters.counter("video.views", "counted", "false").count() - notCounted).isEqualTo(3);
    }

    @Test
    void ac3_after23HoursNo_after24HoursYes() {
        UUID video = video(40);
        UUID kim = UUID.randomUUID();
        started(kim, video, 7200);
        assertThat(report(kim, video, 1800)).isTrue();
        sql.update("UPDATE views SET last_counted_at = now() - interval '23 hours' WHERE user_id = ?", kim);
        assertThat(report(kim, video, 1800)).isFalse();
        sql.update("UPDATE views SET last_counted_at = now() - interval '24 hours 1 second' WHERE user_id = ?", kim);
        assertThat(report(kim, video, 1800)).isTrue();
        assertThat(views(video)).isEqualTo(2);
    }

    @Test
    void ac4_twoReportsAtOnce_oneView() throws Exception {
        UUID video = video(40);
        for (int round = 0; round < 5; round++) {
            UUID kim = UUID.randomUUID();
            started(kim, video, 1800);
            watched(kim, video, 1800, 0);
            Callable<Boolean> call = () -> report(kim, video, 1800);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<Boolean>> both = pool.invokeAll(List.of(call, call));
                assertThat(both.get(0).get() ^ both.get(1).get()).as("exactly one counted").isTrue();
            } finally {
                pool.shutdownNow();
            }
        }
        assertThat(views(video)).isEqualTo(5);
    }

    @Test
    void ac5_halfYesterdayAndAQuarterToday_counts_andThePlayedTimeStartsAgain() {
        UUID video = video(60);
        UUID kim = UUID.randomUUID();
        watched(kim, video, 1800, 86_400);
        started(kim, video, 900);
        assertThat(report(kim, video, 2700)).isTrue();
        assertThat(played(kim, video)).isZero();
        assertThat(views(video)).isEqualTo(1);
    }

    @Test
    void ac6_halfEightDaysAgo_doesNotCount() {
        UUID video = video(60);
        UUID kim = UUID.randomUUID();
        watched(kim, video, 1800, 8 * 86_400L);
        started(kim, video, 900);
        assertThat(report(kim, video, 2700)).isFalse();
        assertThat(played(kim, video)).as("a refused report changes nothing").isEqualTo(1800);
        assertThat(views(video)).isZero();
    }

    @Test
    void onlyACustomer_andTheInputRules() {
        UUID video = video(40);
        UUID user = UUID.randomUUID();
        RecordViewRequest request = RecordViewRequest.newBuilder().setVideoId(video.toString()).setPlayedSec(1800)
                .build();
        for (String role : List.of("VENDOR", "SUPER_ADMIN")) {
            assertThat(refused(() -> as(user, role, channel).recordView(request))).as(role)
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> com.sparta.contracts.video.v1.VideoServiceGrpc.newBlockingStub(channel)
                .recordView(request))).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(refused(() -> report(user, video, -1))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer(user).recordView(RecordViewRequest.newBuilder().setVideoId("nope")
                .build()))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        UUID preparing = video(vendor(), "PREPARING");
        assertThat(refused(() -> report(user, preparing, 1800))).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(refused(() -> report(user, UUID.randomUUID(), 1800))).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(sql.queryForObject("SELECT count(*) FROM views WHERE user_id = ?", Long.class, user)).isZero();
    }
}
