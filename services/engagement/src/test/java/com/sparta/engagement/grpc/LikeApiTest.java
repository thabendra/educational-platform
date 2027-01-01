package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.IdsRequest;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc.EngagementServiceBlockingStub;
import com.sparta.contracts.engagement.v1.LikeState;
import com.sparta.engagement.TestAws;
import com.sparta.engagement.TestSync;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.id.Ids;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Like, Unlike and GetLikeStates (ENG-09 AC-1 to AC-6) through gRPC on a whole Engagement with real PostgreSQL:
 * set-state, the counter and the dirty mark in one transaction, Undo within 10 s, only AVAILABLE videos, the race with
 * a video's delete, the states' rules and access per role.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + LikeApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class LikeApiTest {

    static final String SERVER = "engagement-like-test";

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    MeterRegistry meters;

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("DELETE FROM likes");
        sql.update("DELETE FROM video_counters");
        sql.update("DELETE FROM count_dirty");
        sql.update("DELETE FROM video_copy");
        meters.find(EngagementGrpcService.LIKES_METRIC).counters().forEach(meters::remove);
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    // ── Like and unlike ─────────────────────────────────────────────────────────────────────────────

    @Test
    void ac1_aLikeThenAnUnlikeMovesTheCountOnceEach() {
        UUID video = video("AVAILABLE");
        sql.update("INSERT INTO video_counters (video_id, likes, version) VALUES (?, 10, 7)", video);
        UUID me = Ids.newId();

        LikeState liked = like(me, video);
        assertThat(liked.getVideoId()).isEqualTo(video.toString());
        assertThat(liked.getLikedByMe()).isTrue();
        assertThat(liked.getLikeCount()).isEqualTo(11);
        assertThat(sql.queryForList("SELECT item_type FROM count_dirty WHERE item_id = ?", String.class, video))
                .containsExactly("VIDEO");

        LikeState unliked = unlike(me, video);
        assertThat(unliked.getLikedByMe()).isFalse();
        assertThat(unliked.getLikeCount()).isEqualTo(10);
        assertThat(sql.queryForObject("SELECT version FROM video_counters", Long.class)).isEqualTo(9);
        assertThat(sql.queryForObject("SELECT unliked_at IS NOT NULL FROM likes", Boolean.class)).isTrue();
        assertThat(metric("like", "changed")).isEqualTo(1);
        assertThat(metric("unlike", "changed")).isEqualTo(1);
    }

    @Test
    void aRepeatChangesNothing() {
        UUID video = video("AVAILABLE");
        UUID me = Ids.newId();
        like(me, video);
        sql.update("DELETE FROM count_dirty");

        assertThat(like(me, video).getLikeCount()).isEqualTo(1);
        assertThat(unlike(me, video).getLikeCount()).isZero();
        assertThat(unlike(me, video).getLikeCount()).isZero();
        assertThat(unlike(me, Ids.newId()).getLikedByMe()).isFalse();   // any id; never VIDEO_UNAVAILABLE
        assertThat(sql.queryForObject("SELECT version FROM video_counters", Long.class)).isEqualTo(2);
        assertThat(metric("like", "repeat")).isEqualTo(1);
        assertThat(metric("unlike", "repeat")).isEqualTo(2);
    }

    @Test
    void ac2_aDoubleClickIsOneRowCountedOnce() throws Exception {
        UUID me = Ids.newId();
        for (int round = 0; round < 20; round++) {
            UUID video = video("AVAILABLE");
            List<LikeState> states = parallel(2, i -> like(me, video));

            assertThat(states).extracting(LikeState::getLikeCount).containsOnly(1L);
            assertThat(sql.queryForObject("SELECT count(*) FROM likes WHERE video_id = ?", Integer.class, video))
                    .isEqualTo(1);
            assertThat(sql.queryForObject("SELECT likes FROM video_counters WHERE video_id = ?", Integer.class,
                    video)).isEqualTo(1);
        }
    }

    @Test
    void ac3_aLikeWithinTenSecondsOfTheUnlikeIsAnUndo() {
        UUID video = video("AVAILABLE");
        UUID me = Ids.newId();
        like(me, video);
        sql.update("UPDATE likes SET liked_at = now() - interval '3 days'");
        OffsetDateTime likedAt = sql.queryForObject("SELECT liked_at FROM likes", OffsetDateTime.class);
        unlike(me, video);
        sql.update("UPDATE likes SET unliked_at = now() - interval '5 seconds'");

        LikeState again = like(me, video);

        assertThat(again.getLikeCount()).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT liked_at FROM likes", OffsetDateTime.class)).isEqualTo(likedAt);
        assertThat(sql.queryForObject("SELECT unliked_at IS NULL FROM likes", Boolean.class)).isTrue();
        assertThat(metric("like", "undo")).isEqualTo(1);
    }

    @Test
    void ac4_aLikeAfterElevenSecondsIsAFreshOne() {
        UUID video = video("AVAILABLE");
        UUID me = Ids.newId();
        like(me, video);
        unlike(me, video);
        sql.update("UPDATE likes SET liked_at = now() - interval '3 days', unliked_at = now() - interval '11 seconds'");

        LikeState again = like(me, video);

        assertThat(again.getLikeCount()).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT liked_at > now() - interval '1 minute' FROM likes", Boolean.class))
                .isTrue();
        assertThat(metric("like", "changed")).isEqualTo(2);
        assertThat(metric("like", "undo")).isZero();
    }

    @Test
    void ac5_aDeletedOrNeverPublishedVideoIsUnavailable() {
        UUID deleted = video("DELETED");
        UUID me = Ids.newId();

        for (UUID video : new UUID[] {deleted, Ids.newId()}) {
            assertThat(refused(() -> like(me, video))).isEqualTo(Status.Code.FAILED_PRECONDITION);
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM likes", Integer.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM video_counters", Integer.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM count_dirty", Integer.class)).isZero();
        assertThat(metric("like", "unavailable")).isEqualTo(2);
        assertThat(refused(() -> stub(me, "CUSTOMER").like(IdRequest.newBuilder().setId("nope").build())))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    /**
     * AC-6, ENG-09's half (D236 a): likes race a delete that marks the copy DELETED the way Copies.markDeleted does (a
     * row-locking upsert) and then deletes the video's likes in the same transaction, as ENG-13 will. Each like either
     * commits before the mark, and is deleted with it, or reads DELETED after it; no like row is ever left.
     */
    @Test
    void ac6_aLikeNeverOutlivesTheVideosDelete() throws Exception {
        List<UUID> people = List.of(Ids.newId(), Ids.newId(), Ids.newId(), Ids.newId());
        List<Status.Code> seen = new ArrayList<>();
        for (int run = 0; run < 100; run++) {
            UUID video = video("AVAILABLE");
            List<Status.Code> results = parallel(people.size() + 1, i -> {
                if (i == people.size()) {
                    transactions.executeWithoutResult(tx -> {
                        sql.update("INSERT INTO video_copy (video_id, status, version) VALUES (?, 'DELETED', 9)"
                                + " ON CONFLICT (video_id) DO UPDATE SET status = EXCLUDED.status,"
                                + " version = EXCLUDED.version WHERE video_copy.version < EXCLUDED.version", video);
                        sql.update("DELETE FROM likes WHERE video_id = ?", video);
                    });
                    return Status.Code.OK;
                }
                try {
                    like(people.get(i), video);
                    return Status.Code.OK;
                } catch (StatusRuntimeException e) {
                    return e.getStatus().getCode();
                }
            });

            assertThat(results).isSubsetOf(Status.Code.OK, Status.Code.FAILED_PRECONDITION);
            assertThat(sql.queryForObject("SELECT count(*) FROM likes WHERE video_id = ?", Integer.class, video))
                    .as("run %d", run).isZero();
            seen.addAll(results.subList(0, people.size()));
        }
        // The race really happened: some likes came before the delete (and went with it), some after it.
        assertThat(seen).contains(Status.Code.OK, Status.Code.FAILED_PRECONDITION);
    }

    @Test
    void manyPeopleAtOnceKeepTheCountersEqualToTheRows() throws Exception {
        List<UUID> videos = List.of(video("AVAILABLE"), video("AVAILABLE"), video("AVAILABLE"));
        List<UUID> people = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            people.add(Ids.newId());
        }

        parallel(8, i -> {
            Random random = new Random(i);
            for (int n = 0; n < 40; n++) {
                UUID video = videos.get(random.nextInt(videos.size()));
                if (random.nextBoolean()) {
                    like(people.get(i), video);
                } else {
                    unlike(people.get(i), video);
                }
            }
            return null;
        });

        for (UUID video : videos) {
            assertThat(sql.queryForObject("SELECT COALESCE((SELECT likes FROM video_counters WHERE video_id = ?), 0)",
                    Integer.class, video)).isEqualTo(sql.queryForObject(
                    "SELECT count(*) FROM likes WHERE video_id = ? AND unliked_at IS NULL", Integer.class, video));
        }
    }

    // ── GetLikeStates ───────────────────────────────────────────────────────────────────────────────

    @Test
    void statesComeInTheOrderAskedOnlyACustomersOwnLike() {
        UUID me = Ids.newId();
        UUID liked = video("AVAILABLE");
        UUID unlikedByMe = video("AVAILABLE");
        like(me, liked);
        like(me, unlikedByMe);
        unlike(me, unlikedByMe);
        like(Ids.newId(), unlikedByMe);
        UUID unknown = Ids.newId();

        List<LikeState> states = stub(me, "CUSTOMER").getLikeStates(ids(unlikedByMe, unknown, liked, liked))
                .getItemsList();

        assertThat(states).extracting(LikeState::getVideoId).containsExactly(unlikedByMe.toString(),
                unknown.toString(), liked.toString(), liked.toString());
        assertThat(states).extracting(LikeState::getLikedByMe).containsExactly(false, false, true, true);
        assertThat(states).extracting(LikeState::getLikeCount).containsExactly(1L, 0L, 1L, 1L);
        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            assertThat(stub(me, role).getLikeStates(ids(liked)).getItems(0).getLikedByMe()).isFalse();
        }
        assertThat(refused(() -> stub(null, null).getLikeStates(ids(liked)))).isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    @Test
    void atMostAHundredIdsEachAUuid() {
        UUID me = Ids.newId();
        IdsRequest.Builder hundred = IdsRequest.newBuilder();
        for (int i = 0; i < 100; i++) {
            hundred.addIds(Ids.newId().toString());
        }

        assertThat(stub(me, "CUSTOMER").getLikeStates(hundred.build()).getItemsCount()).isEqualTo(100);
        assertThat(refused(() -> stub(me, "CUSTOMER").getLikeStates(hundred.addIds(Ids.newId().toString()).build())))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> stub(me, "CUSTOMER").getLikeStates(IdsRequest.newBuilder().addIds("x").build())))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(stub(me, "CUSTOMER").getLikeStates(IdsRequest.getDefaultInstance()).getItemsList()).isEmpty();
    }

    @Test
    void onlyACustomerLikes() {
        UUID video = video("AVAILABLE");
        UUID someone = Ids.newId();
        IdRequest request = IdRequest.newBuilder().setId(video.toString()).build();

        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            assertThat(refused(() -> stub(someone, role).like(request))).isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> stub(someone, role).unlike(request))).isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> stub(null, null).like(request))).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(sql.queryForObject("SELECT count(*) FROM likes", Integer.class)).isZero();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID video(String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO video_copy (video_id, vendor_id, status, title, version) VALUES (?, ?, ?, 'A video', 1)",
                id, Ids.newId(), status);
        return id;
    }

    LikeState like(UUID me, UUID video) {
        return stub(me, "CUSTOMER").like(IdRequest.newBuilder().setId(video.toString()).build());
    }

    LikeState unlike(UUID me, UUID video) {
        return stub(me, "CUSTOMER").unlike(IdRequest.newBuilder().setId(video.toString()).build());
    }

    static IdsRequest ids(UUID... ids) {
        IdsRequest.Builder request = IdsRequest.newBuilder();
        for (UUID id : ids) {
            request.addIds(id.toString());
        }
        return request.build();
    }

    double metric(String action, String result) {
        var counter = meters.find(EngagementGrpcService.LIKES_METRIC).tag("action", action).tag("result", result)
                .counter();
        return counter == null ? 0 : counter.count();
    }

    interface Task<T> {
        T run(int index) throws Exception;
    }

    /** {@code threads} tasks started together; their results in index order. */
    static <T> List<T> parallel(int threads, Task<T> task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                Callable<T> call = () -> {
                    start.await();
                    return task.run(index);
                };
                futures.add(pool.submit(call));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }

    EngagementServiceBlockingStub stub(UUID user, String role) {
        EngagementServiceBlockingStub stub = EngagementServiceGrpc.newBlockingStub(channel);
        if (user == null) {
            return stub;
        }
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, user.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }
}
