package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.HashSet;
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
import com.sparta.contracts.engagement.v1.FriendEntry;
import com.sparta.contracts.engagement.v1.FriendPage;
import com.sparta.contracts.engagement.v1.FriendRequest;
import com.sparta.contracts.engagement.v1.FriendRequestPage;
import com.sparta.contracts.engagement.v1.FriendRequestsRequest;
import com.sparta.contracts.engagement.v1.Relation;
import com.sparta.contracts.engagement.v1.RequestDirection;
import com.sparta.contracts.engagement.v1.SearchPageRequest;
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
 * The Friends page (ENG-05 AC-1 to AC-5) through gRPC on a whole Engagement with real PostgreSQL: ListFriends,
 * ListFriendRequests and RemoveFriend, CUSTOMER only; paging by signed cursor, the search, both sides of the pair,
 * suspended and uncopied people, and the remove's counters.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + FriendsPageApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class FriendsPageApiTest {

    static final String SERVER = "engagement-friends-page-test";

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
        sql.update("DELETE FROM friend_pairs");
        sql.update("DELETE FROM user_counters");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM user_copy");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    // ── ListFriends ─────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac1_twentyFiveFriendsAsTwentyThenFiveNewestFirst() {
        List<UUID> before = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            before.add(customer("early" + i, "Early", "Friend"));   // smaller ids: I am their user_hi
        }
        UUID me = customer("me", "Me", "Self");
        List<UUID> after = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            after.add(customer("late" + i, "Late", "Friend"));      // larger ids: I am their user_lo
        }
        List<UUID> all = new ArrayList<>(before);
        all.addAll(after);
        for (int i = 0; i < all.size(); i++) {
            friends(me, all.get(i), i);   // friend i became a friend i minutes after the first
        }

        FriendPage first = listFriends(me, "", 20, "");
        FriendPage second = listFriends(me, "", 20, first.getPageInfo().getEndCursor());

        assertThat(first.getItemsList()).hasSize(20);
        assertThat(first.getPageInfo().getHasNextPage()).isTrue();
        assertThat(second.getItemsList()).hasSize(5);
        assertThat(second.getPageInfo().getHasNextPage()).isFalse();
        assertThat(second.getPageInfo().getEndCursor()).isEmpty();
        List<String> ids = new ArrayList<>();
        first.getItemsList().forEach(e -> ids.add(e.getPerson().getId()));
        second.getItemsList().forEach(e -> ids.add(e.getPerson().getId()));
        assertThat(new HashSet<>(ids)).hasSize(25);
        List<String> newestFirst = all.reversed().stream().map(UUID::toString).toList();
        assertThat(ids).containsExactlyElementsOf(newestFirst);
        FriendEntry newest = first.getItems(0);
        assertThat(newest.getPerson().getUsername()).isEqualTo("late14");
        assertThat(newest.getFriendsSince().getSeconds()).isPositive();
    }

    @Test
    void firstZeroIsTwentyAndMoreThanFiftyIsFieldInvalid() {
        UUID me = customer("me", "Me", "Self");
        for (int i = 0; i < 22; i++) {
            friends(me, customer("f" + i, "F", "Friend"), i);
        }

        assertThat(listFriends(me, "", 0, "").getItemsList()).hasSize(20);
        assertThat(listFriends(me, "", 50, "").getItemsList()).hasSize(22);
        assertThat(refused(() -> listFriends(me, "", 51, ""))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> listFriends(me, "", -1, ""))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void ac2_searchByNameOrUsernameIgnoringCapitals() {
        UUID me = customer("me", "Me", "Self");
        UUID john = customer("john_s", "John", "Smith");
        UUID mary = customer("m_jones", "Mary", "Jones");
        UUID stranger = customer("mark", "Mark", "Stranger");   // not a friend
        friends(me, john, 0);
        friends(me, mary, 1);

        assertThat(ids(listFriends(me, "MAR", 20, ""))).containsExactly(mary.toString());
        assertThat(ids(listFriends(me, "  mary   JONES ", 20, ""))).containsExactly(mary.toString());
        assertThat(ids(listFriends(me, "john_", 20, ""))).containsExactly(john.toString());
        assertThat(ids(listFriends(me, "j%n", 20, ""))).isEmpty();   // wildcards match themselves
        assertThat(ids(listFriends(me, "mark", 20, ""))).isEmpty();
        assertThat(stranger).isNotNull();
        assertThat(refused(() -> listFriends(me, "x".repeat(51), 20, ""))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void aSuspendedFriendStaysAndOneTheCopyLacksHasTheIdOnly() {
        UUID me = customer("me", "Me", "Self");
        UUID suspended = customer("sam", "Sam", "Suspended");
        sql.update("UPDATE user_copy SET status = 'SUSPENDED' WHERE user_id = ?", suspended);
        UUID uncopied = Ids.newId();
        friends(me, suspended, 0);
        friends(me, uncopied, 1);

        FriendPage page = listFriends(me, "", 20, "");

        assertThat(ids(page)).containsExactly(uncopied.toString(), suspended.toString());
        assertThat(page.getItems(0).getPerson().getUsername()).isEmpty();
        assertThat(ids(listFriends(me, "sam", 20, ""))).containsExactly(suspended.toString());
    }

    // ── ListFriendRequests ──────────────────────────────────────────────────────────────────────────

    @Test
    void ac3_receivedAndSentNewestFirst() {
        UUID me = customer("me", "Me", "Self");
        UUID r1 = customer("r1", "R", "One");
        UUID r2 = customer("r2", "R", "Two");
        UUID s1 = customer("s1", "S", "One");
        pending(r1, me, 0);
        pending(r2, me, 1);
        pending(me, s1, 2);
        friends(me, customer("f1", "F", "One"), 3);   // not a request

        FriendRequestPage received = listRequests(me, RequestDirection.RECEIVED, 20, "");
        FriendRequestPage sent = listRequests(me, RequestDirection.SENT, 20, "");

        assertThat(received.getItemsList()).extracting(r -> r.getPerson().getId())
                .containsExactly(r2.toString(), r1.toString());
        assertThat(received.getItemsList()).extracting(FriendRequest::getDirection)
                .containsOnly(RequestDirection.RECEIVED);
        assertThat(sent.getItemsList()).extracting(r -> r.getPerson().getId()).containsExactly(s1.toString());
        assertThat(sent.getItems(0).getDirection()).isEqualTo(RequestDirection.SENT);
        assertThat(sent.getItems(0).getCreatedAt().getSeconds()).isPositive();
    }

    @Test
    void aSuspendedRequesterStaysInReceivedAndTheDirectionIsRequired() {
        UUID me = customer("me", "Me", "Self");
        UUID suspended = customer("sus", "Sus", "Pended");
        pending(suspended, me, 0);
        sql.update("UPDATE user_copy SET status = 'SUSPENDED' WHERE user_id = ?", suspended);

        assertThat(listRequests(me, RequestDirection.RECEIVED, 20, "").getItemsList()).hasSize(1);
        assertThat(refused(() -> listRequests(me, RequestDirection.REQUEST_DIRECTION_UNSPECIFIED, 20, "")))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void requestsPageToo() {
        UUID me = customer("me", "Me", "Self");
        for (int i = 0; i < 3; i++) {
            pending(customer("r" + i, "R", "R"), me, i);
        }

        FriendRequestPage first = listRequests(me, RequestDirection.RECEIVED, 2, "");
        FriendRequestPage second = listRequests(me, RequestDirection.RECEIVED, 2,
                first.getPageInfo().getEndCursor());

        assertThat(first.getItemsList()).hasSize(2);
        assertThat(second.getItemsList()).hasSize(1);
        assertThat(second.getItems(0).getPerson().getUsername()).isEqualTo("r0");
    }

    // ── AC-5: cursors ───────────────────────────────────────────────────────────────────────────────

    @Test
    void ac5_anEditedCursorOrAnotherListsIsInvalid() {
        UUID me = customer("me", "Me", "Self");
        for (int i = 0; i < 3; i++) {
            UUID friend = customer("mary" + i, "Mary", "F");
            friends(me, friend, i);
            pending(customer("r" + i, "R", "R"), me, i);
        }
        String cursor = listFriends(me, "", 2, "").getPageInfo().getEndCursor();
        String requestsCursor = listRequests(me, RequestDirection.RECEIVED, 2, "").getPageInfo().getEndCursor();
        String edited = (cursor.charAt(0) == 'A' ? 'B' : 'A') + cursor.substring(1);

        assertThat(refused(() -> listFriends(me, "", 2, edited))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> listFriends(me, "mary", 2, cursor))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> listFriends(me, "", 2, requestsCursor))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> listRequests(me, RequestDirection.SENT, 2, requestsCursor)))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> listFriends(me, "", 2, "not-a-cursor"))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(listFriends(me, "", 2, cursor).getItemsList()).hasSize(1);
    }

    // ── RemoveFriend ────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac4_removeTakesThemOffBothListsWithoutAnEvent() {
        UUID a = customer("anna", "Anna", "A");
        UUID b = customer("ben", "Ben", "B");
        UUID c = customer("cara", "Cara", "C");
        friends(a, b, 0);
        friends(a, c, 1);

        var state = stub(a, "CUSTOMER").removeFriend(IdRequest.newBuilder().setId(b.toString()).build());

        assertThat(state.getRelation()).isEqualTo(Relation.NONE);
        assertThat(state.getPerson().getUsername()).isEqualTo("ben");
        assertThat(ids(listFriends(a, "", 20, ""))).containsExactly(c.toString());
        assertThat(ids(listFriends(b, "", 20, ""))).isEmpty();
        assertThat(friendCount(a)).isEqualTo(1);
        assertThat(friendCount(b)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isZero();

        var again = stub(b, "CUSTOMER").removeFriend(IdRequest.newBuilder().setId(a.toString()).build());
        assertThat(again.getRelation()).isEqualTo(Relation.NONE);   // safe to repeat, from either side
        assertThat(friendCount(a)).isEqualTo(1);
    }

    @Test
    void removeLeavesRequestsAloneAndSomeoneUnknownIsNotFound() {
        UUID a = customer("anna", "Anna", "A");
        UUID b = customer("ben", "Ben", "B");
        pending(a, b, 0);

        assertThat(stub(b, "CUSTOMER").removeFriend(IdRequest.newBuilder().setId(a.toString()).build())
                .getRelation()).isEqualTo(Relation.NONE);
        assertThat(sql.queryForObject("SELECT status FROM friend_pairs", String.class)).isEqualTo("PENDING");
        assertThat(refused(() -> stub(a, "CUSTOMER").removeFriend(IdRequest.newBuilder()
                .setId(Ids.newId().toString()).build()))).isEqualTo(Status.Code.NOT_FOUND);
    }

    @Test
    void onlyACustomerSeesOrChangesTheirFriends() {
        UUID a = customer("anna", "Anna", "A");
        UUID b = customer("ben", "Ben", "B");
        friends(a, b, 0);
        IdRequest remove = IdRequest.newBuilder().setId(b.toString()).build();
        SearchPageRequest list = SearchPageRequest.getDefaultInstance();
        FriendRequestsRequest requests = FriendRequestsRequest.newBuilder()
                .setDirection(RequestDirection.RECEIVED).build();

        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            assertThat(refused(() -> stub(a, role).listFriends(list))).isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> stub(a, role).listFriendRequests(requests)))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> stub(a, role).removeFriend(remove))).isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> stub(null, null).listFriends(list))).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(friendCount(a)).isEqualTo(1);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID customer(String username, String first, String last) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, first_name, last_name, version, status,"
                + " status_version) VALUES (?, 'CUSTOMER', ?, ?, ?, 1, 'ACTIVE', 1)", id, username, first, last);
        return id;
    }

    /** A and B friends since {@code minute} minutes after a fixed start, with their counters. */
    void friends(UUID a, UUID b, int minute) {
        insertPair(a, b, a, "FRIENDS", minute);
        for (UUID user : new UUID[] {a, b}) {
            sql.update("INSERT INTO user_counters (user_id, friends) VALUES (?, 1)"
                    + " ON CONFLICT (user_id) DO UPDATE SET friends = user_counters.friends + 1", user);
        }
    }

    /** {@code from}'s request to {@code to}, sent {@code minute} minutes after a fixed start. */
    void pending(UUID from, UUID to, int minute) {
        insertPair(from, to, from, "PENDING", minute);
    }

    void insertPair(UUID a, UUID b, UUID requester, String status, int minute) {
        UUID lo = FriendStore.before(a, b) ? a : b;
        UUID hi = lo.equals(a) ? b : a;
        sql.update("INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status, requested_at, friends_since)"
                + " VALUES (?, ?, ?, ?, ?, timestamptz '2026-12-01 10:00+00' + make_interval(mins => ?),"
                + " CASE WHEN ? = 'FRIENDS' THEN timestamptz '2026-12-01 10:00+00' + make_interval(mins => ?) END)",
                Ids.newId(), lo, hi, requester, status, minute, status, minute);
    }

    int friendCount(UUID user) {
        return sql.queryForList("SELECT friends FROM user_counters WHERE user_id = ?", Integer.class, user).stream()
                .findFirst().orElse(0);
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

    FriendPage listFriends(UUID me, String search, int first, String after) {
        return stub(me, "CUSTOMER").listFriends(SearchPageRequest.newBuilder().setSearch(search)
                .setPage(PageRequest.newBuilder().setFirst(first).setAfter(after)).build());
    }

    FriendRequestPage listRequests(UUID me, RequestDirection direction, int first, String after) {
        return stub(me, "CUSTOMER").listFriendRequests(FriendRequestsRequest.newBuilder().setDirection(direction)
                .setPage(PageRequest.newBuilder().setFirst(first).setAfter(after)).build());
    }

    static List<String> ids(FriendPage page) {
        return page.getItemsList().stream().map(e -> e.getPerson().getId()).toList();
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }
}
