package com.sparta.engagement.friends;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sparta.engagement.TestAws;
import com.sparta.engagement.TestSync;
import com.sparta.engagement.friends.FriendRequests.Outcome;
import com.sparta.engagement.friends.FriendRequests.Relation;
import com.sparta.engagement.friends.FriendRequests.Sent;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

/**
 * Sending a friend request (ENG-03 AC-1 to AC-7) on a whole Engagement with real PostgreSQL: the pair row, the
 * counters and the outbox in one transaction, the limits under parallel calls, the 7-day rule on the database's clock
 * (D207 a), and the crossed request accepted with the accept steps (D206 a).
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class FriendRequestsTest {

    static final ObjectMapper JSON = new ObjectMapper();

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
    FriendRequests requests;

    UUID a;
    UUID b;

    @BeforeEach
    void clean() {
        sql.update("DELETE FROM friend_pairs");
        sql.update("DELETE FROM user_counters");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM user_copy");
        a = customer("anna");
        b = customer("ben");
    }

    // ── AC-1 to AC-3 ────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac1_aRequestIsOnePendingRowOneCountAndOneEvent() throws Exception {
        Sent sent = requests.send(a, b);

        assertThat(sent.relation()).isEqualTo(Relation.REQUEST_SENT);
        assertThat(sent.outcome()).isEqualTo(Outcome.SENT);
        assertThat(sent.person()).isEqualTo(new FriendStore.Person(b, "ben", "Ben", "Doe"));
        Map<String, Object> row = sql.queryForMap("SELECT * FROM friend_pairs");
        assertThat(row.get("user_lo")).isEqualTo(FriendStore.before(a, b) ? a : b);
        assertThat(row.get("user_hi")).isEqualTo(FriendStore.before(a, b) ? b : a);
        assertThat(row).containsEntry("requester_id", a).containsEntry("status", "PENDING")
                .containsEntry("declined_at", null).containsEntry("friends_since", null);
        assertThat(pendingSent(a)).isEqualTo(1);
        List<JsonNode> events = events("engagement.friend_requested");
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("from").asText()).isEqualTo(a.toString());
        assertThat(events.get(0).get("to").asText()).isEqualTo(b.toString());
        assertThat(events.get(0).get("fromUsername").asText()).isEqualTo("anna");
        assertThat(sql.queryForObject("SELECT destination || ' ' || aggregate_id || ' ' || aggregate_version"
                + " FROM outbox", String.class)).isEqualTo("topic:sparta-engagement-events " + row.get("id") + " 0");
    }

    @Test
    void ac2_aDoubleClickOrTwoDevicesMakeOneRequest() throws Exception {
        List<Object> results = parallel(List.of(() -> requests.send(a, b), () -> requests.send(a, b)));
        Sent again = requests.send(a, b);

        assertThat(results).allSatisfy(r -> assertThat(((Sent) r).relation()).isEqualTo(Relation.REQUEST_SENT));
        assertThat(again.outcome()).isEqualTo(Outcome.REPEAT);
        assertThat(sql.queryForObject("SELECT count(*) FROM friend_pairs", Integer.class)).isEqualTo(1);
        assertThat(pendingSent(a)).isEqualTo(1);
        assertThat(events("engagement.friend_requested")).hasSize(1);
    }

    @Test
    void ac3_fiftyWaitingStopsEveryParallelRequest() throws Exception {
        sql.update("INSERT INTO user_counters (user_id, pending_sent) VALUES (?, 50)", a);
        List<Callable<Object>> calls = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID other = customer("other" + i);
            calls.add(() -> requests.send(a, other));
        }

        List<Object> results = parallel(calls);

        assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOfSatisfying(SpartaException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.PENDING_LIMIT)));
        assertThat(pendingSent(a)).isEqualTo(50);
        assertThat(sql.queryForObject("SELECT count(*) FROM friend_pairs", Integer.class)).isZero();
        assertThat(events("engagement.friend_requested")).isEmpty();
    }

    @Test
    void theFiftiethRequestPassesAndTheFiftyFirstDoesNot() {
        sql.update("INSERT INTO user_counters (user_id, pending_sent) VALUES (?, 49)", a);
        requests.send(a, b);
        UUID c = customer("cara");

        assertThat(pendingSent(a)).isEqualTo(50);
        assertCode(() -> requests.send(a, c), ErrorCode.PENDING_LIMIT);
    }

    @Test
    void aSenderWithFiveHundredFriendsIsStoppedAtOnce() {
        sql.update("INSERT INTO user_counters (user_id, friends) VALUES (?, 500)", a);

        assertCode(() -> requests.send(a, b), ErrorCode.FRIEND_LIMIT);
        assertThat(sql.queryForObject("SELECT count(*) FROM friend_pairs", Integer.class)).isZero();
        assertThat(pendingSent(a)).isZero();
    }

    // ── AC-4 and AC-5: the 7-day rule ───────────────────────────────────────────────────────────────

    @Test
    void ac4_aDeclinedSenderWaitsSevenDays() throws Exception {
        UUID pair = declined(a, 3);

        assertCode(() -> requests.send(a, b), ErrorCode.DECLINED_RECENTLY);
        sql.update("UPDATE friend_pairs SET declined_at = now() - interval '8 days', version = version + 1");
        Sent sent = requests.send(a, b);

        assertThat(sent.relation()).isEqualTo(Relation.REQUEST_SENT);
        Map<String, Object> row = sql.queryForMap("SELECT * FROM friend_pairs");
        assertThat(row).containsEntry("id", pair).containsEntry("requester_id", a).containsEntry("status", "PENDING")
                .containsEntry("declined_at", null).containsEntry("version", 2L);
        assertThat(sql.queryForObject("SELECT requested_at > created_at FROM friend_pairs", Boolean.class)).isTrue();
        assertThat(pendingSent(a)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT aggregate_version FROM outbox", Long.class)).isEqualTo(2L);
        assertThat(events("engagement.friend_requested")).hasSize(1);
    }

    @Test
    void ac5_theOneWhoDeclinedMayAskAtOnce() throws Exception {
        declined(a, 3);

        Sent sent = requests.send(b, a);

        assertThat(sent.relation()).isEqualTo(Relation.REQUEST_SENT);
        assertThat(sql.queryForMap("SELECT requester_id, status FROM friend_pairs"))
                .containsEntry("requester_id", b).containsEntry("status", "PENDING");
        assertThat(pendingSent(b)).isEqualTo(1);
        assertThat(events("engagement.friend_requested").get(0).get("from").asText()).isEqualTo(b.toString());
    }

    // ── AC-6 and the crossed request ────────────────────────────────────────────────────────────────

    @Test
    void ac6_friendsAlreadyChangesNothing() {
        sql.update("INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status, friends_since)"
                + " VALUES (?, ?, ?, ?, 'FRIENDS', now())", Ids.newId(), lo(), hi(), b);

        Sent sent = requests.send(a, b);

        assertThat(sent.relation()).isEqualTo(Relation.FRIENDS);
        assertThat(sent.outcome()).isEqualTo(Outcome.REPEAT);
        assertThat(sql.queryForObject("SELECT version FROM friend_pairs", Long.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM user_counters", Integer.class)).isZero();
    }

    @Test
    void aCrossedRequestIsAcceptedOneFriendshipNoRequestLeft() throws Exception {
        requests.send(b, a);

        Sent sent = requests.send(a, b);

        assertThat(sent.relation()).isEqualTo(Relation.FRIENDS);
        assertThat(sent.outcome()).isEqualTo(Outcome.CROSSED);
        Map<String, Object> row = sql.queryForMap("SELECT * FROM friend_pairs");
        assertThat(row).containsEntry("status", "FRIENDS").containsEntry("requester_id", b)
                .containsEntry("version", 1L);
        assertThat(row.get("friends_since")).isNotNull();
        assertThat(pendingSent(a)).isZero();
        assertThat(pendingSent(b)).isZero();
        assertThat(friends(a)).isEqualTo(1);
        assertThat(friends(b)).isEqualTo(1);
        assertThat(events("engagement.friend_requested")).hasSize(1);
        List<JsonNode> accepted = events("engagement.friend_accepted");
        assertThat(accepted).hasSize(1);
        assertThat(accepted.get(0).get("from").asText()).isEqualTo(b.toString());
        assertThat(accepted.get(0).get("to").asText()).isEqualTo(a.toString());
        assertThat(accepted.get(0).get("toUsername").asText()).isEqualTo("anna");
    }

    @Test
    void aCrossedRequestAtTheFriendLimitStaysPending() throws Exception {
        requests.send(b, a);
        sql.update("UPDATE user_counters SET friends = 500 WHERE user_id = ?", b);

        assertCode(() -> requests.send(a, b), ErrorCode.FRIEND_LIMIT);

        assertThat(sql.queryForObject("SELECT status FROM friend_pairs", String.class)).isEqualTo("PENDING");
        assertThat(pendingSent(b)).isEqualTo(1);
        assertThat(friends(b)).isEqualTo(500);
        assertThat(events("engagement.friend_accepted")).isEmpty();
    }

    @Test
    void twoPeopleAskingEachOtherAtOnceEndAsFriends() throws Exception {
        parallel(List.of(() -> requests.send(a, b), () -> requests.send(b, a)));

        assertThat(sql.queryForObject("SELECT status FROM friend_pairs", String.class)).isEqualTo("FRIENDS");
        assertThat(pendingSent(a) + pendingSent(b)).isZero();
        assertThat(friends(a) + friends(b)).isEqualTo(2);
        assertThat(events("engagement.friend_requested")).hasSize(1);
        assertThat(events("engagement.friend_accepted")).hasSize(1);
    }

    @Test
    void idsWithTheFirstBitSetSortAsPostgreSqlDoes() {
        // Signed, f… sorts before 0…; PostgreSQL's uuid order (unsigned) puts it last: user_lo < user_hi must hold.
        UUID high = UUID.fromString("f0000000-0000-4000-8000-000000000001");
        sql.update("INSERT INTO user_copy (user_id, role, username, first_name, last_name, version, status,"
                + " status_version) VALUES (?, 'CUSTOMER', 'high', 'High', 'Bit', 1, 'ACTIVE', 1)", high);

        requests.send(a, high);
        requests.send(high, a);

        assertThat(sql.queryForMap("SELECT user_lo, user_hi, status FROM friend_pairs"))
                .containsEntry("user_hi", high).containsEntry("status", "FRIENDS");
        assertThat(FriendStore.before(a, high)).isTrue();
        assertThat(FriendStore.before(high, a)).isFalse();
        assertThat(FriendStore.before(a, a)).isFalse();
    }

    // ── AC-7 ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac7_aSuspendedCustomerAVendorMyselfOrNobodyIsNotFound() {
        UUID suspended = customer("sam");
        sql.update("UPDATE user_copy SET status = 'SUSPENDED' WHERE user_id = ?", suspended);
        UUID vendor = customer("vera");
        sql.update("UPDATE user_copy SET role = 'VENDOR' WHERE user_id = ?", vendor);

        for (UUID to : new UUID[] {suspended, vendor, a, Ids.newId()}) {
            assertCode(() -> requests.send(a, to), ErrorCode.NOT_FOUND);
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM friend_pairs", Integer.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isZero();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID customer(String username) {
        UUID id = Ids.newId();
        String first = Character.toUpperCase(username.charAt(0)) + username.substring(1);
        sql.update("INSERT INTO user_copy (user_id, role, username, first_name, last_name, version, status,"
                + " status_version) VALUES (?, 'CUSTOMER', ?, ?, 'Doe', 1, 'ACTIVE', 1)", id, username, first);
        return id;
    }

    /** A pair where b declined a's request {@code days} ago. */
    UUID declined(UUID requester, int days) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status, declined_at, requested_at,"
                + " created_at) VALUES (?, ?, ?, ?, 'DECLINED', now() - make_interval(days => ?),"
                + " now() - interval '10 days', now() - interval '10 days')", id, lo(), hi(), requester, days);
        return id;
    }

    UUID lo() {
        return FriendStore.before(a, b) ? a : b;
    }

    UUID hi() {
        return FriendStore.before(a, b) ? b : a;
    }

    int pendingSent(UUID user) {
        return sql.queryForList("SELECT pending_sent FROM user_counters WHERE user_id = ?", Integer.class, user)
                .stream().findFirst().orElse(0);
    }

    int friends(UUID user) {
        return sql.queryForList("SELECT friends FROM user_counters WHERE user_id = ?", Integer.class, user)
                .stream().findFirst().orElse(0);
    }

    List<JsonNode> events(String type) throws Exception {
        List<JsonNode> payloads = new ArrayList<>();
        for (String payload : sql.queryForList("SELECT payload::text FROM outbox WHERE type = ? ORDER BY id",
                String.class, type)) {
            payloads.add(JSON.readTree(payload));
        }
        return payloads;
    }

    static void assertCode(Runnable call, ErrorCode code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(SpartaException.class,
                e -> assertThat(e.code()).isEqualTo(code));
    }

    /** The calls started together; each one's result, or the exception it threw. */
    static List<Object> parallel(List<Callable<Object>> calls) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(calls.size())) {
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<Object> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return call.call();
                    } catch (SpartaException e) {
                        return e;
                    }
                }));
            }
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }
}
