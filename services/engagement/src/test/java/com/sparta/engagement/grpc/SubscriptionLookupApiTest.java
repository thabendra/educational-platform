package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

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

import com.sparta.contracts.engagement.v1.ListSubscribersRequest;
import com.sparta.contracts.engagement.v1.ListSubscribersResponse;
import com.sparta.contracts.engagement.v1.SubscriptionLookupServiceGrpc;
import com.sparta.contracts.engagement.v1.SubscriptionLookupServiceGrpc.SubscriptionLookupServiceBlockingStub;
import com.sparta.contracts.engagement.v1.UserRequest;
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

/**
 * SubscriptionLookupService (ENG-08 AC-1 to AC-3, D231 a, D233 a) through gRPC on a whole Engagement with real
 * PostgreSQL. AC-4 (each method only its caller's identity) is the mesh's: test_generate_policies.py checks its routes.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + SubscriptionLookupApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class SubscriptionLookupApiTest {

    static final String SERVER = "engagement-subscription-lookup-test";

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
    DataSource dataSource;

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("DELETE FROM subscriptions");
        sql.update("DELETE FROM user_copy");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    // ── GetSubscribedChannels ───────────────────────────────────────────────────────────────────────

    @Test
    void ac1_theChannelsIFollowNewestFirstWithoutRemovedOnes() {
        UUID me = Ids.newId();
        UUID oldest = vendor("ACTIVE");
        UUID removed = vendor("DELETED");
        UUID newest = vendor("SUSPENDED");   // a suspended vendor's channel stays (E-4)
        subscribed(me, oldest, 3);
        subscribed(me, removed, 2);
        subscribed(me, newest, 1);
        subscribed(Ids.newId(), vendor("ACTIVE"), 0);   // someone else's

        assertThat(channels(me)).containsExactly(newest.toString(), oldest.toString());
    }

    @Test
    void aChannelTheCopyLacksStaysAndNoneIsEmpty() {
        UUID me = Ids.newId();
        UUID uncopied = Ids.newId();
        subscribed(me, uncopied, 1);

        assertThat(channels(me)).containsExactly(uncopied.toString());   // D231 a, as My subscriptions
        assertThat(channels(Ids.newId())).isEmpty();
        assertThat(refused(() -> stub(null).getSubscribedChannels(UserRequest.newBuilder().setUserId("nope").build())))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    // ── ListSubscribers ─────────────────────────────────────────────────────────────────────────────

    @Test
    void ac2_twelveHundredThirtyFourSubscribersInThreePages() {
        UUID shop = vendor("ACTIVE");
        sql.update("INSERT INTO subscriptions (user_id, channel_id) SELECT gen_random_uuid(), ? "
                + "FROM generate_series(1, 1234)", shop);
        sql.update("INSERT INTO subscriptions (user_id, channel_id) VALUES (?, ?)", Ids.newId(), vendor("ACTIVE"));

        List<Integer> sizes = new ArrayList<>();
        List<String> all = new ArrayList<>();
        String after = "";
        do {
            ListSubscribersResponse page = subscribers(shop, after, 0);   // 0 is the default, 500
            sizes.add(page.getUserIdsCount());
            all.addAll(page.getUserIdsList());
            after = page.getNextCursor();
            assertThat(after.isEmpty() || after.equals(page.getUserIds(page.getUserIdsCount() - 1))).isTrue();
        } while (!after.isEmpty());

        assertThat(sizes).containsExactly(500, 500, 234);
        assertThat(all).doesNotHaveDuplicates().containsExactlyElementsOf(sql.queryForList(
                "SELECT user_id::text FROM subscriptions WHERE channel_id = ? ORDER BY user_id", String.class, shop));
    }

    @Test
    void aSmallPageSuspendedCustomersIncludedAndAnEmptyChannel() {
        UUID shop = vendor("ACTIVE");
        UUID suspended = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, version, status, status_version)"
                + " VALUES (?, 'CUSTOMER', 'sus', 1, 'SUSPENDED', 1)", suspended);
        UUID low = UUID.fromString("00000000-0000-7000-8000-000000000001");
        UUID high = UUID.fromString("f0000000-0000-7000-8000-000000000001");   // after low in PostgreSQL's order
        for (UUID user : new UUID[] {high, suspended, low}) {
            subscribed(user, shop, 1);
        }

        ListSubscribersResponse first = subscribers(shop, "", 2);
        ListSubscribersResponse second = subscribers(shop, first.getNextCursor(), 2);

        assertThat(first.getUserIdsList()).hasSize(2).startsWith(low.toString());
        assertThat(second.getUserIdsList()).containsExactly(high.toString());
        assertThat(second.getNextCursor()).isEmpty();
        assertThat(first.getUserIdsList()).contains(suspended.toString());
        ListSubscribersResponse none = subscribers(vendor("ACTIVE"), "", 0);
        assertThat(none.getUserIdsList()).isEmpty();
        assertThat(none.getNextCursor()).isEmpty();
    }

    @Test
    void ac3_aPageAboveFiveHundredOrABadIdIsInvalid() {
        UUID shop = vendor("ACTIVE");

        assertThat(subscribers(shop, "", 500).getUserIdsList()).isEmpty();
        for (int size : new int[] {501, 600, -1}) {
            assertThat(refused(() -> subscribers(shop, "", size))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        }
        assertThat(refused(() -> subscribers(shop, "nope", 0))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> stub(null).listSubscribers(ListSubscribersRequest.newBuilder().setChannelId("x")
                .build()))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    // ── callers and the bound ───────────────────────────────────────────────────────────────────────

    @Test
    void aCallForAUserIsNotAServiceCall() {
        UUID me = Ids.newId();
        Metadata user = new Metadata();
        user.put(CallerContext.USER_ID, me.toString());
        user.put(CallerContext.USER_ROLE, "CUSTOMER");

        assertThat(refused(() -> stub(user).getSubscribedChannels(UserRequest.newBuilder().setUserId(me.toString())
                .build()))).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(() -> stub(user).listSubscribers(ListSubscribersRequest.newBuilder()
                .setChannelId(me.toString()).build()))).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    @Test
    void aSlowDatabaseIsUnavailableWithinTheBound() throws Exception {
        UUID me = Ids.newId();
        UUID shop = vendor("ACTIVE");
        subscribed(me, shop, 1);

        try (Connection locker = dataSource.getConnection()) {
            locker.setAutoCommit(false);
            try (Statement lock = locker.createStatement()) {
                lock.execute("LOCK TABLE subscriptions IN ACCESS EXCLUSIVE MODE");   // the reads must wait
            }
            for (Runnable call : new Runnable[] {() -> channels(me), () -> subscribers(shop, "", 0)}) {
                long start = System.nanoTime();
                assertThat(refused(call)).isEqualTo(Status.Code.UNAVAILABLE);
                assertThat((System.nanoTime() - start) / 1_000_000).isBetween(450L, 3_000L);
            }
            locker.rollback();
        }
        assertThat(channels(me)).containsExactly(shop.toString());
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID vendor(String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, vendor_name, version, status, status_version)"
                + " VALUES (?, 'VENDOR', ?, 'Shop', 1, ?, 1)", id, "v" + id.toString().substring(0, 8), status);
        return id;
    }

    void subscribed(UUID user, UUID shop, int daysAgo) {
        sql.update("INSERT INTO subscriptions (user_id, channel_id, created_at)"
                + " VALUES (?, ?, now() - make_interval(days => ?))", user, shop, daysAgo);
    }

    List<String> channels(UUID user) {
        return stub(null).getSubscribedChannels(UserRequest.newBuilder().setUserId(user.toString()).build())
                .getChannelIdsList();
    }

    ListSubscribersResponse subscribers(UUID shop, String after, int size) {
        return stub(null).listSubscribers(ListSubscribersRequest.newBuilder().setChannelId(shop.toString())
                .setAfter(after).setPageSize(size).build());
    }

    SubscriptionLookupServiceBlockingStub stub(Metadata headers) {
        SubscriptionLookupServiceBlockingStub stub = SubscriptionLookupServiceGrpc.newBlockingStub(channel);
        return headers == null ? stub : stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }
}
