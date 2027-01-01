package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.IdsRequest;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc.EngagementServiceBlockingStub;
import com.sparta.contracts.engagement.v1.SubscriptionState;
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
 * Subscribe, Unsubscribe and GetSubscriptionStates (ENG-07 AC-1 to AC-4, AC-6) through gRPC on a whole Engagement with
 * real PostgreSQL: set-state, the counters and the dirty mark in one transaction, the 1,000 limit under parallel calls,
 * which channels may be followed, the states' rules and access per role.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + SubscribeApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class SubscribeApiTest {

    static final String SERVER = "engagement-subscribe-test";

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

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("DELETE FROM subscriptions");
        sql.update("DELETE FROM channel_counters");
        sql.update("DELETE FROM count_dirty");
        sql.update("DELETE FROM user_counters");
        sql.update("DELETE FROM user_copy");
        meters.find(EngagementGrpcService.SUBSCRIPTIONS_METRIC).counters().forEach(meters::remove);
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    // ── Subscribe and unsubscribe ───────────────────────────────────────────────────────────────────

    @Test
    void ac1_subscribeCountsOnceAndMarksTheChannel() {
        UUID me = Ids.newId();
        UUID other = Ids.newId();
        UUID shop = vendor("ACTIVE");
        subscribe(other, shop);
        sql.update("DELETE FROM count_dirty");

        SubscriptionState state = subscribe(me, shop);

        assertThat(state.getChannelId()).isEqualTo(shop.toString());
        assertThat(state.getSubscribedByMe()).isTrue();
        assertThat(state.getSubscriberCount()).isEqualTo(2);
        assertThat(mySubscriptions(me)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT version FROM channel_counters WHERE channel_id = ?", Long.class, shop))
                .isEqualTo(2);
        assertThat(sql.queryForList("SELECT item_type FROM count_dirty WHERE item_id = ?", String.class, shop))
                .containsExactly("CHANNEL");
        assertThat(metric("subscribe", "changed")).isEqualTo(2);
    }

    @Test
    void aRepeatChangesNothingAndASuspendedVendorCanBeFollowed() {
        UUID me = Ids.newId();
        UUID shop = vendor("SUSPENDED");   // a suspended vendor's channel stays visible (E-4)
        subscribe(me, shop);
        sql.update("DELETE FROM count_dirty");

        SubscriptionState again = subscribe(me, shop);

        assertThat(again.getSubscribedByMe()).isTrue();
        assertThat(again.getSubscriberCount()).isEqualTo(1);
        assertThat(mySubscriptions(me)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM count_dirty", Integer.class)).isZero();
        assertThat(sql.queryForObject("SELECT version FROM channel_counters", Long.class)).isEqualTo(1);
        assertThat(metric("subscribe", "repeat")).isEqualTo(1);
    }

    @Test
    void ac2_aDoubleClickIsOneRowCountedOnce() throws Exception {
        UUID me = Ids.newId();
        for (int round = 0; round < 20; round++) {
            UUID shop = vendor("ACTIVE");
            List<SubscriptionState> states = parallel(2, i -> subscribe(me, shop));

            assertThat(states).extracting(SubscriptionState::getSubscriberCount).containsOnly(1L);
            assertThat(sql.queryForObject("SELECT count(*) FROM subscriptions WHERE channel_id = ?", Integer.class,
                    shop)).isEqualTo(1);
            assertThat(sql.queryForObject("SELECT subscribers FROM channel_counters WHERE channel_id = ?",
                    Integer.class, shop)).isEqualTo(1);
        }
        assertThat(mySubscriptions(me)).isEqualTo(20);
    }

    @Test
    void ac3_theThousandthOfFiveParallelSubscribesWinsAlone() throws Exception {
        UUID me = Ids.newId();
        sql.update("INSERT INTO user_counters (user_id, subscriptions) VALUES (?, 999)", me);
        List<UUID> shops = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            shops.add(vendor("ACTIVE"));
        }

        List<Status.Code> results = parallel(5, i -> {
            try {
                subscribe(me, shops.get(i));
                return Status.Code.OK;
            } catch (StatusRuntimeException e) {
                return e.getStatus().getCode();
            }
        });

        assertThat(results).filteredOn(code -> code == Status.Code.OK).hasSize(1);
        assertThat(results).filteredOn(code -> code == Status.Code.RESOURCE_EXHAUSTED).hasSize(4);
        assertThat(mySubscriptions(me)).isEqualTo(1000);
        assertThat(sql.queryForObject("SELECT count(*) FROM subscriptions WHERE user_id = ?", Integer.class, me))
                .isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM channel_counters", Integer.class)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM count_dirty", Integer.class)).isEqualTo(1);
        assertThat(metric("subscribe", "limit")).isEqualTo(4);
    }

    @Test
    void atTheLimitARepeatIsNoError() {
        UUID me = Ids.newId();
        UUID shop = vendor("ACTIVE");
        subscribe(me, shop);
        sql.update("UPDATE user_counters SET subscriptions = 1000 WHERE user_id = ?", me);

        assertThat(subscribe(me, shop).getSubscribedByMe()).isTrue();
        assertThat(refused(() -> subscribe(me, vendor("ACTIVE")))).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    }

    @Test
    void ac4_unsubscribeThenSubscribeAgain() {
        UUID me = Ids.newId();
        UUID other = Ids.newId();
        UUID shop = vendor("ACTIVE");
        subscribe(other, shop);
        subscribe(me, shop);
        sql.update("DELETE FROM count_dirty");

        SubscriptionState off = unsubscribe(me, shop);

        assertThat(off.getSubscribedByMe()).isFalse();
        assertThat(off.getSubscriberCount()).isEqualTo(1);
        assertThat(mySubscriptions(me)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM count_dirty", Integer.class)).isEqualTo(1);
        SubscriptionState on = subscribe(me, shop);
        assertThat(on.getSubscriberCount()).isEqualTo(2);
        assertThat(sql.queryForObject("SELECT version FROM channel_counters", Long.class)).isEqualTo(4);
        assertThat(metric("unsubscribe", "changed")).isEqualTo(1);
    }

    @Test
    void unsubscribeWhenNotSubscribedOrFromARemovedVendorStillWorks() {
        UUID me = Ids.newId();
        UUID shop = vendor("ACTIVE");
        subscribe(me, shop);
        sql.update("UPDATE user_copy SET status = 'DELETED' WHERE user_id = ?", shop);

        assertThat(unsubscribe(me, shop).getSubscriberCount()).isZero();   // D226 a: no channel check
        assertThat(mySubscriptions(me)).isZero();
        SubscriptionState again = unsubscribe(me, shop);
        assertThat(again.getSubscribedByMe()).isFalse();
        assertThat(unsubscribe(me, Ids.newId()).getSubscriberCount()).isZero();
        assertThat(metric("unsubscribe", "repeat")).isEqualTo(2);
    }

    @Test
    void ac6_onlyAnActiveOrSuspendedVendorsChannel() {
        UUID me = Ids.newId();
        UUID removed = vendor("DELETED");
        UUID customer = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, version, status, status_version)"
                + " VALUES (?, 'CUSTOMER', 'cara', 1, 'ACTIVE', 1)", customer);

        for (UUID id : new UUID[] {removed, customer, Ids.newId()}) {
            assertThat(refused(() -> subscribe(me, id))).isEqualTo(Status.Code.NOT_FOUND);
        }
        assertThat(refused(() -> stub(me, "CUSTOMER").subscribe(IdRequest.newBuilder().setId("nope").build())))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(sql.queryForObject("SELECT count(*) FROM subscriptions", Integer.class)).isZero();
    }

    @Test
    void manyPeopleAtOnceKeepTheCountersEqualToTheRows() throws Exception {
        List<UUID> shops = List.of(vendor("ACTIVE"), vendor("ACTIVE"), vendor("ACTIVE"));
        List<UUID> people = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            people.add(Ids.newId());
        }

        parallel(8, i -> {
            Random random = new Random(i);
            for (int n = 0; n < 40; n++) {
                UUID shop = shops.get(random.nextInt(shops.size()));
                if (random.nextBoolean()) {
                    subscribe(people.get(i), shop);
                } else {
                    unsubscribe(people.get(i), shop);
                }
            }
            return null;
        });

        for (UUID shop : shops) {
            assertThat(sql.queryForObject("SELECT COALESCE((SELECT subscribers FROM channel_counters"
                    + " WHERE channel_id = ?), 0)", Integer.class, shop)).isEqualTo(
                    sql.queryForObject("SELECT count(*) FROM subscriptions WHERE channel_id = ?", Integer.class, shop));
        }
        for (UUID person : people) {
            assertThat(mySubscriptions(person)).isEqualTo(
                    sql.queryForObject("SELECT count(*) FROM subscriptions WHERE user_id = ?", Integer.class, person));
        }
    }

    // ── GetSubscriptionStates ───────────────────────────────────────────────────────────────────────

    @Test
    void statesComeInTheOrderAskedUnknownOnesFalseAndZero() {
        UUID me = Ids.newId();
        UUID followed = vendor("ACTIVE");
        UUID notFollowed = vendor("ACTIVE");
        subscribe(me, followed);
        subscribe(Ids.newId(), notFollowed);
        UUID unknown = Ids.newId();

        List<SubscriptionState> states = stub(me, "CUSTOMER").getSubscriptionStates(ids(notFollowed, unknown,
                followed, followed)).getItemsList();

        assertThat(states).extracting(SubscriptionState::getChannelId).containsExactly(notFollowed.toString(),
                unknown.toString(), followed.toString(), followed.toString());
        assertThat(states).extracting(SubscriptionState::getSubscribedByMe).containsExactly(false, false, true, true);
        assertThat(states).extracting(SubscriptionState::getSubscriberCount).containsExactly(1L, 0L, 1L, 1L);
        assertThat(stub(me, "CUSTOMER").getSubscriptionStates(IdsRequest.getDefaultInstance()).getItemsList())
                .isEmpty();
    }

    @Test
    void statesForAnyLoggedInRoleButOnlyACustomerIsSubscribed() {
        UUID shop = vendor("ACTIVE");
        UUID vendorViewer = Ids.newId();
        subscribe(vendorViewer, shop);   // as a customer; the same id asking as a vendor sees no state of its own

        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            SubscriptionState state = stub(vendorViewer, role).getSubscriptionStates(ids(shop)).getItems(0);
            assertThat(state.getSubscribedByMe()).isFalse();
            assertThat(state.getSubscriberCount()).isEqualTo(1);
        }
        assertThat(refused(() -> stub(null, null).getSubscriptionStates(ids(shop))))
                .isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    @Test
    void atMostAHundredIdsEachAUuid() {
        UUID me = Ids.newId();
        IdsRequest.Builder hundred = IdsRequest.newBuilder();
        for (int i = 0; i < 100; i++) {
            hundred.addIds(Ids.newId().toString());
        }

        assertThat(stub(me, "CUSTOMER").getSubscriptionStates(hundred.build()).getItemsCount()).isEqualTo(100);
        assertThat(refused(() -> stub(me, "CUSTOMER").getSubscriptionStates(hundred.addIds(Ids.newId().toString())
                .build()))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> stub(me, "CUSTOMER").getSubscriptionStates(IdsRequest.newBuilder()
                .addIds("nope").build()))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void onlyACustomerSubscribes() {
        UUID shop = vendor("ACTIVE");
        UUID someone = Ids.newId();
        IdRequest request = IdRequest.newBuilder().setId(shop.toString()).build();

        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            assertThat(refused(() -> stub(someone, role).subscribe(request))).isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> stub(someone, role).unsubscribe(request)))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> stub(null, null).subscribe(request))).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(sql.queryForObject("SELECT count(*) FROM subscriptions", Integer.class)).isZero();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID vendor(String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, vendor_name, version, status, status_version)"
                + " VALUES (?, 'VENDOR', ?, ?, 1, ?, 1)", id, "shop" + id.toString().substring(0, 8), "Shop", status);
        return id;
    }

    SubscriptionState subscribe(UUID me, UUID shop) {
        return stub(me, "CUSTOMER").subscribe(IdRequest.newBuilder().setId(shop.toString()).build());
    }

    SubscriptionState unsubscribe(UUID me, UUID shop) {
        return stub(me, "CUSTOMER").unsubscribe(IdRequest.newBuilder().setId(shop.toString()).build());
    }

    int mySubscriptions(UUID me) {
        return sql.queryForList("SELECT subscriptions FROM user_counters WHERE user_id = ?", Integer.class, me)
                .stream().findFirst().orElse(0);
    }

    static IdsRequest ids(UUID... ids) {
        IdsRequest.Builder request = IdsRequest.newBuilder();
        for (UUID id : ids) {
            request.addIds(id.toString());
        }
        return request.build();
    }

    double metric(String action, String result) {
        var counter = meters.find(EngagementGrpcService.SUBSCRIPTIONS_METRIC).tag("action", action)
                .tag("result", result).counter();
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
