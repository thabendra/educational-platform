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

import org.junit.jupiter.api.AfterAll;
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
import com.sparta.contracts.engagement.v1.Relation;
import com.sparta.engagement.TestAws;
import com.sparta.engagement.TestSync;
import com.sparta.engagement.friends.FriendAnswers.Action;
import com.sparta.engagement.friends.FriendAnswers.Answer;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

/**
 * Accepting, declining and cancelling a friend request (ENG-04 AC-1 to AC-7) on a whole Engagement with real
 * PostgreSQL: the pair, both counters and the outbox in one transaction; ALREADY_HANDLED for an answer to a request
 * that is gone; the friend limit under an accept; and the races of AC-4 (100 runs) and AC-7 (1,000 runs, D217 a).
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class FriendAnswersTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final ExecutorService POOL = Executors.newFixedThreadPool(3);

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
    }

    @AfterAll
    static void stop() {
        POOL.shutdownNow();
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    FriendRequests requests;

    @Autowired
    FriendAnswers answers;

    UUID a;
    UUID b;

    @BeforeEach
    void clean() {
        sql.update("DELETE FROM user_copy");
        reset();
        a = customer("anna");
        b = customer("ben");
    }

    void reset() {
        sql.update("DELETE FROM friend_pairs");
        sql.update("DELETE FROM user_counters");
        sql.update("DELETE FROM outbox");
    }

    // ── AC-1 to AC-3 ────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac1_acceptMakesFriendsOnBothSides() throws Exception {
        requests.send(a, b);

        Answer answer = answers.answer(Action.ACCEPT, b, a);

        assertThat(answer.relation()).isEqualTo(Relation.FRIENDS);
        assertThat(answer.person().id()).isEqualTo(a);
        assertThat(answer.person().username()).isEqualTo("anna");
        assertThat(sql.queryForObject("SELECT status FROM friend_pairs", String.class)).isEqualTo("FRIENDS");
        assertThat(counters(a)).containsEntry("friends", 1).containsEntry("pending_sent", 0);
        assertThat(counters(b)).containsEntry("friends", 1).containsEntry("pending_sent", 0);
        List<JsonNode> accepted = events("engagement.friend_accepted");
        assertThat(accepted).hasSize(1);
        assertThat(accepted.get(0).get("from").asText()).isEqualTo(a.toString());
        assertThat(accepted.get(0).get("to").asText()).isEqualTo(b.toString());
        assertThat(accepted.get(0).get("toUsername").asText()).isEqualTo("ben");
    }

    @Test
    void ac1_aSecondAcceptIsFriendsAgainWithoutASecondEvent() throws Exception {
        requests.send(a, b);
        answers.answer(Action.ACCEPT, b, a);

        assertThat(answers.answer(Action.ACCEPT, b, a).relation()).isEqualTo(Relation.FRIENDS);
        assertThat(answers.answer(Action.ACCEPT, a, b).relation()).isEqualTo(Relation.FRIENDS);
        assertThat(events("engagement.friend_accepted")).hasSize(1);
        assertThat(counters(a)).containsEntry("friends", 1);
    }

    @Test
    void ac2_declineQuietlyEndsTheRequest() throws Exception {
        requests.send(a, b);

        Answer answer = answers.answer(Action.DECLINE, b, a);
        Answer again = answers.answer(Action.DECLINE, b, a);

        assertThat(answer.relation()).isEqualTo(Relation.NONE);
        assertThat(again.relation()).isEqualTo(Relation.NONE);
        Map<String, Object> row = sql.queryForMap("SELECT status, declined_at, requester_id FROM friend_pairs");
        assertThat(row).containsEntry("status", "DECLINED").containsEntry("requester_id", a);
        assertThat(row.get("declined_at")).isNotNull();
        assertThat(counters(a)).containsEntry("pending_sent", 0).containsEntry("friends", 0);
        List<JsonNode> declined = events("engagement.friend_request_declined");
        assertThat(declined).hasSize(1);   // once, and only Notification listens: nothing reaches the sender
        assertThat(declined.get(0).get("from").asText()).isEqualTo(a.toString());
        assertThat(declined.get(0).get("to").asText()).isEqualTo(b.toString());
        assertCode(() -> answers.answer(Action.ACCEPT, b, a), ErrorCode.ALREADY_HANDLED);
        assertCode(() -> answers.answer(Action.CANCEL, a, b), ErrorCode.ALREADY_HANDLED);
        assertCode(() -> answers.answer(Action.DECLINE, a, b), ErrorCode.ALREADY_HANDLED);   // a was declined
    }

    @Test
    void ac3_acceptAfterACancelIsAlreadyHandled() throws Exception {
        requests.send(a, b);

        Answer cancelled = answers.answer(Action.CANCEL, a, b);

        assertThat(cancelled.relation()).isEqualTo(Relation.NONE);
        assertThat(sql.queryForObject("SELECT count(*) FROM friend_pairs", Integer.class)).isZero();
        assertThat(counters(a)).containsEntry("pending_sent", 0);
        List<JsonNode> events = events("engagement.friend_request_cancelled");
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("from").asText()).isEqualTo(a.toString());
        assertThat(events.get(0).get("to").asText()).isEqualTo(b.toString());
        assertThat(sql.queryForObject("SELECT aggregate_version FROM outbox WHERE type = ?", Long.class,
                "engagement.friend_request_cancelled")).isEqualTo(1L);   // the request's 0, plus 1 (D216 a)
        assertCode(() -> answers.answer(Action.ACCEPT, b, a), ErrorCode.ALREADY_HANDLED);
        assertCode(() -> answers.answer(Action.DECLINE, b, a), ErrorCode.ALREADY_HANDLED);
        assertCode(() -> answers.answer(Action.CANCEL, a, b), ErrorCode.ALREADY_HANDLED);
    }

    @Test
    void onlyTheRecipientAnswersAndOnlyTheRequesterCancels() {
        requests.send(a, b);

        assertCode(() -> answers.answer(Action.ACCEPT, a, b), ErrorCode.ALREADY_HANDLED);
        assertCode(() -> answers.answer(Action.DECLINE, a, b), ErrorCode.ALREADY_HANDLED);
        assertCode(() -> answers.answer(Action.CANCEL, b, a), ErrorCode.ALREADY_HANDLED);
        assertCode(() -> answers.answer(Action.ACCEPT, a, a), ErrorCode.ALREADY_HANDLED);
        assertCode(() -> answers.answer(Action.ACCEPT, a, Ids.newId()), ErrorCode.ALREADY_HANDLED);
        assertThat(sql.queryForObject("SELECT status FROM friend_pairs", String.class)).isEqualTo("PENDING");
        assertThat(counters(a)).containsEntry("pending_sent", 1);
    }

    @Test
    void aDeclineIsNotUndoneAndTheSevenDayRuleFollows() {
        requests.send(a, b);
        answers.answer(Action.DECLINE, b, a);

        assertCode(() -> requests.send(a, b), ErrorCode.DECLINED_RECENTLY);
        assertThat(requests.send(b, a).relation()).isEqualTo(FriendRequests.Relation.REQUEST_SENT);
    }

    // ── AC-4 to AC-7 ────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac4_crossedRequestsAlwaysEndAsOneFriendship() throws Exception {
        for (int run = 0; run < 100; run++) {
            reset();

            parallel(List.of(() -> requests.send(a, b), () -> requests.send(b, a)));

            assertThat(sql.queryForList("SELECT status FROM friend_pairs", String.class)).as("run %d", run)
                    .containsExactly("FRIENDS");
            assertThat(counters(a)).as("run %d", run).containsEntry("friends", 1).containsEntry("pending_sent", 0);
            assertThat(counters(b)).as("run %d", run).containsEntry("friends", 1).containsEntry("pending_sent", 0);
        }
    }

    @Test
    void ac5_acceptAtFiveHundredFriendsKeepsTheRequest() throws Exception {
        requests.send(a, b);
        sql.update("INSERT INTO user_counters (user_id, friends) VALUES (?, 500)", b);

        assertCode(() -> answers.answer(Action.ACCEPT, b, a), ErrorCode.FRIEND_LIMIT);

        assertThat(sql.queryForObject("SELECT status FROM friend_pairs", String.class)).isEqualTo("PENDING");
        assertThat(counters(a)).containsEntry("friends", 0).containsEntry("pending_sent", 1);
        assertThat(counters(b)).containsEntry("friends", 500);
        assertThat(events("engagement.friend_accepted")).isEmpty();
    }

    @Test
    void ac5_twoAcceptsForTheFiveHundredthFriendLetOnlyOneIn() throws Exception {
        UUID c = customer("cara");
        requests.send(a, b);
        requests.send(c, b);
        sql.update("INSERT INTO user_counters (user_id, friends) VALUES (?, 499)"
                + " ON CONFLICT (user_id) DO UPDATE SET friends = 499", b);

        List<Object> results = parallel(List.of(() -> answers.answer(Action.ACCEPT, b, a),
                () -> answers.answer(Action.ACCEPT, b, c)));

        assertThat(results).filteredOn(Answer.class::isInstance).hasSize(1);
        assertThat(results).filteredOn(r -> r instanceof SpartaException e && e.code() == ErrorCode.FRIEND_LIMIT)
                .hasSize(1);
        assertThat(counters(b)).containsEntry("friends", 500);
        assertThat(sql.queryForList("SELECT status FROM friend_pairs ORDER BY status", String.class))
                .containsExactly("FRIENDS", "PENDING");
    }

    @Test
    void ac6_aSuspendedRequestersRequestCanBeAccepted() {
        requests.send(a, b);
        sql.update("UPDATE user_copy SET status = 'SUSPENDED' WHERE user_id = ?", a);

        Answer answer = answers.answer(Action.ACCEPT, b, a);

        assertThat(answer.relation()).isEqualTo(Relation.FRIENDS);
        assertThat(answer.person().username()).isEqualTo("anna");   // the card at any status (D214 a)
    }

    @Test
    void theCardOfSomeoneTheCopyLacksIsTheIdOnly() {
        requests.send(a, b);
        sql.update("DELETE FROM user_copy WHERE user_id = ?", a);

        Answer answer = answers.answer(Action.DECLINE, b, a);

        assertThat(answer.person()).isEqualTo(new FriendStore.Person(a, null, null, null));
    }

    @Test
    void ac7_acceptsAcrossATriangleNeverDeadlock() throws Exception {
        UUID c = customer("cara");
        for (int run = 0; run < 1000; run++) {
            reset();
            requests.send(a, b);
            requests.send(b, c);
            requests.send(c, a);

            List<Object> results = parallel(List.of(() -> answers.answer(Action.ACCEPT, b, a),
                    () -> answers.answer(Action.ACCEPT, c, b), () -> answers.answer(Action.ACCEPT, a, c)));

            assertThat(results).as("run %d", run).allMatch(Answer.class::isInstance);
        }
        assertThat(sql.queryForList("SELECT status FROM friend_pairs", String.class))
                .containsExactly("FRIENDS", "FRIENDS", "FRIENDS");
        for (UUID person : new UUID[] {a, b, c}) {
            assertThat(counters(person)).containsEntry("friends", 2).containsEntry("pending_sent", 0);
        }
    }

    @Test
    void aTriangleOfAcceptsMakingNewCounterRowsNeverDeadlocks() throws Exception {
        // Each accept makes both people's counters rows: inserted requester first, A–B, B–C and C–A could wait on
        // each other in a circle; the smaller id first (as the locks) cannot.
        UUID c = customer("cara");
        for (int run = 0; run < 100; run++) {
            reset();
            requests.send(a, b);
            requests.send(b, c);
            requests.send(c, a);
            sql.update("DELETE FROM user_counters");

            List<Object> results = parallel(List.of(() -> answers.answer(Action.ACCEPT, b, a),
                    () -> answers.answer(Action.ACCEPT, c, b), () -> answers.answer(Action.ACCEPT, a, c)));

            assertThat(results).as("run %d", run).allMatch(Answer.class::isInstance);
            assertThat(counters(a)).as("run %d", run).containsEntry("friends", 2);
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID customer(String username) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, first_name, last_name, version, status,"
                + " status_version) VALUES (?, 'CUSTOMER', ?, ?, 'Doe', 1, 'ACTIVE', 1)", id, username, username);
        return id;
    }

    Map<String, Object> counters(UUID user) {
        return sql.queryForList("SELECT friends, pending_sent FROM user_counters WHERE user_id = ?", user).stream()
                .findFirst().orElse(Map.of("friends", 0, "pending_sent", 0));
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

    /** The calls started together; each one's result, or the SpartaException it threw (any other fails the test). */
    static List<Object> parallel(List<Callable<Object>> calls) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (Callable<Object> call : calls) {
            futures.add(POOL.submit(() -> {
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
