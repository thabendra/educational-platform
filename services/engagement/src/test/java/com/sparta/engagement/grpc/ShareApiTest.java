package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc.EngagementServiceBlockingStub;
import com.sparta.contracts.engagement.v1.ShareVideoRequest;
import com.sparta.contracts.test.EventContract;
import com.sparta.engagement.TestAws;
import com.sparta.engagement.TestSync;
import com.sparta.engagement.friends.FriendStore;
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
 * ShareVideo (ENG-12 AC-1 to AC-5) through gRPC on a whole Engagement with real PostgreSQL: friends only and all or
 * nothing, once per click (the idempotencyKey), only an AVAILABLE video, one engagement.video_shared per new row
 * against contracts/asyncapi/events.yaml, the race with a friend's removal, and the metric.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + ShareApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class ShareApiTest {

    static final String SERVER = "engagement-share-test";
    static final String SHARED = "engagement.video_shared";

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
    MeterRegistry meters;

    @Autowired
    DataSource dataSource;

    ManagedChannel channel;
    UUID anna;
    UUID video;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("DELETE FROM shares");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM friend_pairs");
        sql.update("DELETE FROM user_counters");
        sql.update("DELETE FROM video_copy");
        sql.update("DELETE FROM user_copy");
        meters.find(EngagementGrpcService.SHARES_METRIC).counters().forEach(meters::remove);
        anna = customer("anna", "ACTIVE");
        video = video("AVAILABLE");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    @Test
    void ac1_threeFriendsAreThreeRowsAndThreeNotices() {
        List<UUID> friends = List.of(friend("ben"), friend("cleo"), friend("dan"));

        assertThat(share(anna, Ids.newId(), video, friends)).isEqualTo(3);

        assertThat(sql.queryForList("SELECT to_user FROM shares WHERE from_user = ? AND video_id = ?", UUID.class,
                anna, video)).containsExactlyInAnyOrderElementsOf(friends);
        assertThat(sql.queryForList("SELECT payload->>'to' FROM outbox WHERE type = ?", String.class, SHARED))
                .containsExactlyInAnyOrderElementsOf(friends.stream().map(UUID::toString).toList());
        for (String event : events()) {
            EventContract.assertValid(SHARED, event);
        }
        assertThat(sql.queryForObject("SELECT payload->>'fromUsername' || '|' || (payload->>'videoTitle')"
                + " FROM outbox LIMIT 1", String.class)).isEqualTo("anna|A video");
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox o JOIN shares s ON s.id = o.aggregate_id"
                + " WHERE o.aggregate_version = 1", Integer.class)).isEqualTo(3);   // each row its aggregate (D244 a)
        assertThat(metric("shared")).isEqualTo(1);
    }

    @Test
    void ac2_theSameKeyTwiceSharesOnce() {
        List<UUID> friends = List.of(friend("ben"), friend("cleo"), friend("dan"));
        UUID key = Ids.newId();

        assertThat(share(anna, key, video, friends)).isEqualTo(3);
        assertThat(share(anna, key, video, friends)).isEqualTo(3);

        assertThat(count("shares")).isEqualTo(3);
        assertThat(count("outbox")).isEqualTo(3);
        assertThat(metric("repeat")).isEqualTo(1);

        assertThat(share(anna, Ids.newId(), video, friends)).isEqualTo(3);   // a new click: new notices
        assertThat(count("shares")).isEqualTo(6);
        assertThat(count("outbox")).isEqualTo(6);
    }

    @Test
    void ac2_aDoubleClickAtOnceSharesOnce() throws Exception {
        List<UUID> friends = List.of(friend("ben"), friend("cleo"), friend("dan"));
        for (int round = 0; round < 20; round++) {
            UUID key = Ids.newId();
            List<Long> counts = parallel(2, i -> share(anna, key, video, friends));

            assertThat(counts).containsOnly(3L);
            assertThat(sql.queryForObject("SELECT count(*) FROM shares WHERE client_request_id = ?", Integer.class,
                    key)).isEqualTo(3);
        }
        assertThat(count("outbox")).isEqualTo(60);
        assertThat(metric("shared")).isEqualTo(20);
        assertThat(metric("repeat")).isEqualTo(20);
    }

    @Test
    void d242_aRetryGetsTheFirstAnswerWhateverChangedSince() {
        UUID ben = friend("ben");
        UUID key = Ids.newId();
        share(anna, key, video, List.of(ben));
        sql.update("DELETE FROM friend_pairs");
        sql.update("UPDATE video_copy SET status = 'DELETED'");

        assertThat(share(anna, key, video, List.of(ben))).isEqualTo(1);
        assertThat(share(anna, key, Ids.newId(), List.of(friend("cleo")))).isEqualTo(1);   // the key decides
        assertThat(count("shares")).isEqualTo(1);
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void ac3_oneThatIsNotAFriendSharesNothing() {
        UUID ben = friend("ben");
        UUID stranger = customer("stranger", "ACTIVE");
        UUID pending = customer("pending", "ACTIVE");
        pair(anna, pending, "PENDING");
        UUID declined = customer("declined", "ACTIVE");
        pair(anna, declined, "DECLINED");

        for (UUID other : new UUID[] {stranger, pending, declined, Ids.newId()}) {
            assertThat(refused(() -> share(anna, Ids.newId(), video, List.of(ben, other))))
                    .isEqualTo(Status.Code.FAILED_PRECONDITION);
        }
        assertThat(count("shares")).isZero();
        assertThat(count("outbox")).isZero();
        assertThat(metric("not_friends")).isEqualTo(4);
    }

    @Test
    void ac4_aWrongListIsRefused() {
        List<UUID> twentyOne = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            twentyOne.add(friend("f" + i));
        }
        UUID ben = twentyOne.getFirst();

        assertThat(share(anna, Ids.newId(), video, twentyOne.subList(0, 20))).isEqualTo(20);
        for (List<UUID> wrong : List.of(twentyOne, List.<UUID>of(), List.of(anna), List.of(ben, anna),
                List.of(ben, ben))) {
            assertThat(refused(() -> share(anna, Ids.newId(), video, wrong))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        }
        assertThat(refused(() -> stub(anna, "CUSTOMER").shareVideo(request(Ids.newId().toString(),
                video.toString(), List.of(ben.toString(), "not-an-id"))))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> stub(anna, "CUSTOMER").shareVideo(request("x", video.toString(),
                List.of(ben.toString()))))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> stub(anna, "CUSTOMER").shareVideo(request(Ids.newId().toString(), "x",
                List.of(ben.toString()))))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(count("shares")).isEqualTo(20);
    }

    @Test
    void ac5_aDeletedOrUnknownVideoIsUnavailable() {
        UUID ben = friend("ben");
        UUID deleted = video("DELETED");

        for (UUID gone : new UUID[] {deleted, Ids.newId()}) {
            assertThat(refused(() -> share(anna, Ids.newId(), gone, List.of(ben))))
                    .isEqualTo(Status.Code.FAILED_PRECONDITION);
        }
        assertThat(count("shares")).isZero();
        assertThat(count("outbox")).isZero();
        assertThat(metric("unavailable")).isEqualTo(2);
    }

    @Test
    void aSuspendedFriendStillGetsTheShare() {
        UUID ben = customer("ben", "SUSPENDED");
        pair(anna, ben, "FRIENDS");

        assertThat(share(anna, Ids.newId(), video, List.of(ben))).isEqualTo(1);
        assertThat(count("outbox")).isEqualTo(1);
    }

    /**
     * D243 a: a share racing the removal of one of its friends is either all of it, committed before the removal, or
     * NOT_FRIENDS; a row for the removed friend is never written after the removal.
     */
    @Test
    void d243_aShareNeverReachesAFriendRemovedBeforeIt() throws Exception {
        UUID ben = friend("ben");
        List<Status.Code> seen = new ArrayList<>();
        Random jitter = new Random(12);
        for (int run = 0; run < 50; run++) {
            long delayMs = jitter.nextInt(9);   // the removal a little later or not: both orders happen
            UUID cleo = friend("cleo" + run);
            UUID key = Ids.newId();
            List<Status.Code> results = parallel(2, i -> {
                if (i == 1) {
                    Thread.sleep(delayMs);
                    stub(anna, "CUSTOMER").removeFriend(IdRequest.newBuilder().setId(cleo.toString()).build());
                    return Status.Code.OK;
                }
                try {
                    share(anna, key, video, List.of(ben, cleo));
                    return Status.Code.OK;
                } catch (StatusRuntimeException e) {
                    return e.getStatus().getCode();
                }
            });

            int rows = sql.queryForObject("SELECT count(*) FROM shares WHERE client_request_id = ?", Integer.class,
                    key);
            if (results.getFirst() == Status.Code.OK) {
                assertThat(rows).as("run %d", run).isEqualTo(2);
            } else {
                assertThat(results.getFirst()).isEqualTo(Status.Code.FAILED_PRECONDITION);
                assertThat(rows).as("run %d", run).isZero();
            }
            assertThat(refused(() -> share(anna, Ids.newId(), video, List.of(cleo))))
                    .isEqualTo(Status.Code.FAILED_PRECONDITION);   // after the removal: never
            seen.add(results.getFirst());
        }
        assertThat(seen).contains(Status.Code.OK, Status.Code.FAILED_PRECONDITION);
    }

    /** D243 a, the lock itself: a removal not yet committed holds the share back, which then sees it. */
    @Test
    void d243_aShareWaitsForARemovalInFlight() throws Exception {
        UUID ben = friend("ben");
        UUID cleo = friend("cleo");
        try (Connection remover = dataSource.getConnection();
                ExecutorService pool = Executors.newSingleThreadExecutor()) {
            remover.setAutoCommit(false);
            try (PreparedStatement delete = remover.prepareStatement(
                    "DELETE FROM friend_pairs WHERE ? IN (user_lo, user_hi) AND ? IN (user_lo, user_hi)")) {
                delete.setObject(1, anna);
                delete.setObject(2, cleo);
                assertThat(delete.executeUpdate()).isEqualTo(1);
            }
            Future<Status.Code> sharing = pool.submit(() -> {
                try {
                    share(anna, Ids.newId(), video, List.of(ben, cleo));
                    return Status.Code.OK;
                } catch (StatusRuntimeException e) {
                    return e.getStatus().getCode();
                }
            });

            assertThat(catchThrowableOfType(TimeoutException.class, () -> sharing.get(500, TimeUnit.MILLISECONDS)))
                    .as("the share waits for the removal").isNotNull();
            remover.commit();

            assertThat(sharing.get(5, TimeUnit.SECONDS)).isEqualTo(Status.Code.FAILED_PRECONDITION);
        }
        assertThat(count("shares")).isZero();
        assertThat(count("outbox")).isZero();
    }

    @Test
    void onlyACustomerShares() {
        UUID ben = friend("ben");
        ShareVideoRequest request = request(Ids.newId().toString(), video.toString(), List.of(ben.toString()));

        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            assertThat(refused(() -> stub(anna, role).shareVideo(request))).isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> stub(null, null).shareVideo(request))).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(count("shares")).isZero();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    long share(UUID me, UUID key, UUID videoId, List<UUID> friends) {
        return stub(me, "CUSTOMER").shareVideo(request(key.toString(), videoId.toString(),
                friends.stream().map(UUID::toString).toList())).getSharedWithCount();
    }

    static ShareVideoRequest request(String key, String videoId, List<String> friends) {
        return ShareVideoRequest.newBuilder().setIdempotencyKey(key).setVideoId(videoId).addAllFriendIds(friends)
                .build();
    }

    UUID customer(String username, String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, first_name, last_name, version, status,"
                + " status_version) VALUES (?, 'CUSTOMER', ?, 'F', 'L', 1, ?, 1)", id, username, status);
        return id;
    }

    /** A new customer, Anna's friend. */
    UUID friend(String username) {
        UUID id = customer(username, "ACTIVE");
        pair(anna, id, "FRIENDS");
        return id;
    }

    void pair(UUID a, UUID b, String status) {
        UUID lo = FriendStore.before(a, b) ? a : b;
        sql.update("INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status, friends_since, declined_at)"
                + " VALUES (?, ?, ?, ?, ?, CASE WHEN ? = 'FRIENDS' THEN now() END, CASE WHEN ? = 'DECLINED' THEN now() END)",
                Ids.newId(), lo, lo.equals(a) ? b : a, a, status, status, status);
    }

    UUID video(String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO video_copy (video_id, vendor_id, status, title, version) VALUES (?, ?, ?, 'A video', 1)",
                id, Ids.newId(), status);
        return id;
    }

    int count(String table) {
        return sql.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    /** The outbox rows as the relay sends them: the Envelope with its payload. */
    List<String> events() {
        return sql.queryForList("SELECT json_build_object('eventId', id, 'type', type, 'schemaVersion', schema_version,"
                + " 'occurredAt', to_char(occurred_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'),"
                + " 'aggregateId', aggregate_id, 'aggregateVersion', aggregate_version, 'payload', payload)::text"
                + " FROM outbox WHERE type = ?", String.class, SHARED);
    }

    double metric(String result) {
        var counter = meters.find(EngagementGrpcService.SHARES_METRIC).tag("result", result).counter();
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
