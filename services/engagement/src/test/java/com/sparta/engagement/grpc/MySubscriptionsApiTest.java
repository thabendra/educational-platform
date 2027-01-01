package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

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
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc.EngagementServiceBlockingStub;
import com.sparta.contracts.engagement.v1.SearchPageRequest;
import com.sparta.contracts.engagement.v1.SubscriptionEntry;
import com.sparta.contracts.engagement.v1.SubscriptionPage;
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

/**
 * ListMySubscriptions (ENG-07 AC-4, AC-5, FR-SB-01, FR-SB-05) through gRPC on a whole Engagement with real PostgreSQL:
 * newest first, the search by channel name, DELETED channels left out, channels the copy lacks, paging and cursors,
 * access per role.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + MySubscriptionsApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class MySubscriptionsApiTest {

    static final String SERVER = "engagement-my-subscriptions-test";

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

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("DELETE FROM subscriptions");
        sql.update("DELETE FROM channel_counters");
        sql.update("DELETE FROM count_dirty");
        sql.update("DELETE FROM user_counters");
        sql.update("DELETE FROM user_copy");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    @Test
    void ac5_newestFirstAndTheSearchFiltersByChannelName() {
        UUID me = Ids.newId();
        UUID cooking = vendor("Cooking With Ana", "ACTIVE");
        UUID chess = vendor("Chess_Club", "ACTIVE");
        UUID coding = vendor("Coding Daily", "ACTIVE");
        subscribed(me, cooking, 3);   // days ago
        subscribed(me, chess, 2);
        subscribed(me, coding, 1);
        subscribed(Ids.newId(), vendor("Someone Else's", "ACTIVE"), 0);   // not mine

        assertThat(ids(list(me, "", 20, ""))).containsExactly(coding.toString(), chess.toString(), cooking.toString());
        assertThat(ids(list(me, "CO", 20, ""))).containsExactly(coding.toString(), cooking.toString());
        assertThat(ids(list(me, "  cooking   with ", 20, ""))).containsExactly(cooking.toString());
        assertThat(ids(list(me, "s_c", 20, ""))).containsExactly(chess.toString());   // _ is itself
        assertThat(ids(list(me, "c%b", 20, ""))).isEmpty();
        SubscriptionEntry newest = list(me, "", 20, "").getItems(0);
        assertThat(Instant.ofEpochSecond(newest.getSubscribedAt().getSeconds()))
                .isBetween(Instant.now().minusSeconds(2 * 86_400), Instant.now());
        assertThat(refused(() -> list(me, "x".repeat(51), 20, ""))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void ac4_subscribingAgainShowsTheNewDate() {
        UUID me = Ids.newId();
        UUID shop = vendor("Shop", "ACTIVE");
        UUID older = vendor("Older", "ACTIVE");
        subscribed(me, shop, 5);
        subscribed(me, older, 1);
        sql.update("INSERT INTO user_counters (user_id, subscriptions) VALUES (?, 2)", me);
        sql.update("INSERT INTO channel_counters (channel_id, subscribers) VALUES (?, 1)", shop);

        stub(me, "CUSTOMER").unsubscribe(IdRequest.newBuilder().setId(shop.toString()).build());
        stub(me, "CUSTOMER").subscribe(IdRequest.newBuilder().setId(shop.toString()).build());

        SubscriptionPage page = list(me, "", 20, "");
        assertThat(ids(page)).containsExactly(shop.toString(), older.toString());
        assertThat(Instant.ofEpochSecond(page.getItems(0).getSubscribedAt().getSeconds()))
                .isAfter(Instant.now().minusSeconds(60));
    }

    @Test
    void aDeletedChannelIsLeftOutAndOneTheCopyLacksStays() {
        UUID me = Ids.newId();
        UUID removed = vendor("Gone", "DELETED");
        UUID suspended = vendor("Paused Shop", "SUSPENDED");
        UUID uncopied = Ids.newId();
        subscribed(me, removed, 3);
        subscribed(me, suspended, 2);
        subscribed(me, uncopied, 1);

        assertThat(ids(list(me, "", 20, ""))).containsExactly(uncopied.toString(), suspended.toString());
        assertThat(ids(list(me, "shop", 20, ""))).containsExactly(suspended.toString());
        assertThat(ids(list(me, "gone", 20, ""))).isEmpty();
    }

    @Test
    void twentyFiveAsTwentyThenFive() {
        UUID me = Ids.newId();
        List<String> newestFirst = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            UUID shop = vendor("Shop " + i, "ACTIVE");
            sql.update("INSERT INTO subscriptions (user_id, channel_id, created_at)"
                    + " VALUES (?, ?, timestamptz '2026-12-01 10:00+00' + make_interval(mins => ?))", me, shop, i);
            newestFirst.addFirst(shop.toString());
        }

        SubscriptionPage first = list(me, "", 0, "");   // 0 is the default, 20
        SubscriptionPage second = list(me, "", 0, first.getPageInfo().getEndCursor());

        assertThat(first.getItemsList()).hasSize(20);
        assertThat(first.getPageInfo().getHasNextPage()).isTrue();
        assertThat(second.getItemsList()).hasSize(5);
        assertThat(second.getPageInfo().getHasNextPage()).isFalse();
        assertThat(second.getPageInfo().getEndCursor()).isEmpty();
        List<String> all = new ArrayList<>(ids(first));
        all.addAll(ids(second));
        assertThat(all).containsExactlyElementsOf(newestFirst);
        assertThat(list(me, "", 50, "").getItemsList()).hasSize(25);
        assertThat(refused(() -> list(me, "", 51, ""))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void anEditedCursorOrAnotherSearchsOrAnotherListsIsInvalid() {
        UUID me = Ids.newId();
        for (int i = 0; i < 3; i++) {
            subscribed(me, vendor("Shop " + i, "ACTIVE"), i);
        }
        String cursor = list(me, "", 2, "").getPageInfo().getEndCursor();
        String edited = (cursor.charAt(0) == 'A' ? 'B' : 'A') + cursor.substring(1);
        String friendsCursor = cursorOfTheFriendsList(me);

        assertThat(refused(() -> list(me, "", 2, edited))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> list(me, "shop", 2, cursor))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> list(me, "", 2, friendsCursor))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(list(me, "", 2, cursor).getItemsList()).hasSize(1);
    }

    @Test
    void onlyACustomerListsTheirSubscriptions() {
        UUID me = Ids.newId();
        subscribed(me, vendor("Shop", "ACTIVE"), 1);

        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            assertThat(refused(() -> stub(me, role).listMySubscriptions(SearchPageRequest.getDefaultInstance())))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> stub(null, null).listMySubscriptions(SearchPageRequest.getDefaultInstance())))
                .isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(list(me, "", 0, "").getItemsList()).hasSize(1);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID vendor(String name, String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, vendor_name, version, status, status_version)"
                + " VALUES (?, 'VENDOR', ?, ?, 1, ?, 1)", id, "v" + id.toString().substring(0, 8), name, status);
        return id;
    }

    /** {@code me} following {@code shop} since {@code daysAgo} days. */
    void subscribed(UUID me, UUID shop, int daysAgo) {
        sql.update("INSERT INTO subscriptions (user_id, channel_id, created_at)"
                + " VALUES (?, ?, now() - make_interval(days => ?))", me, shop, daysAgo);
    }

    /** A cursor of ListFriends for the same person: signed by the same key, made for another list. */
    String cursorOfTheFriendsList(UUID me) {
        for (int i = 0; i < 2; i++) {
            UUID friend = Ids.newId();
            boolean meFirst = FriendStore.before(me, friend);
            sql.update("INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status, friends_since)"
                    + " VALUES (?, ?, ?, ?, 'FRIENDS', now())", Ids.newId(), meFirst ? me : friend,
                    meFirst ? friend : me, me);
        }
        return stub(me, "CUSTOMER").listFriends(SearchPageRequest.newBuilder()
                .setPage(PageRequest.newBuilder().setFirst(1)).build()).getPageInfo().getEndCursor();
    }

    SubscriptionPage list(UUID me, String search, int first, String after) {
        return stub(me, "CUSTOMER").listMySubscriptions(SearchPageRequest.newBuilder().setSearch(search)
                .setPage(PageRequest.newBuilder().setFirst(first).setAfter(after)).build());
    }

    static List<String> ids(SubscriptionPage page) {
        return page.getItemsList().stream().map(SubscriptionEntry::getChannelId).toList();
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
