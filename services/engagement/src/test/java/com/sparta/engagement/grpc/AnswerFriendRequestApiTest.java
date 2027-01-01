package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.SQLException;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc.EngagementServiceBlockingStub;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.Relation;
import com.sparta.contracts.engagement.v1.RelationState;
import com.sparta.contracts.test.EventContract;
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
 * gRPC EngagementService/AcceptFriendRequest, DeclineFriendRequest and CancelFriendRequest (ENG-04) as GraphQL calls
 * them: CUSTOMER only, the replies, the errors as gRPC codes, the three events against events.yaml (EventContract),
 * engagement_friend_answers_total by action and result, and the deadlock check of engagement_db_deadlocks_total.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + AnswerFriendRequestApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class AnswerFriendRequestApiTest {

    static final String SERVER = "engagement-answers-test";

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
    UUID anna;
    UUID ben;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("DELETE FROM friend_pairs");
        sql.update("DELETE FROM user_counters");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM user_copy");
        meters.find(EngagementGrpcService.ANSWERS_METRIC).counters().forEach(meters::remove);
        anna = customer("anna");
        ben = customer("ben");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    @Test
    void acceptGivesFriendsWithTheRequestersCard() {
        call(anna, s -> s::sendFriendRequest, ben);

        RelationState state = call(ben, s -> s::acceptFriendRequest, anna);

        assertThat(state.getRelation()).isEqualTo(Relation.FRIENDS);
        assertThat(state.getPerson().getId()).isEqualTo(anna.toString());
        assertThat(state.getPerson().getUsername()).isEqualTo("anna");
        EventContract.assertValid("engagement.friend_accepted", event("engagement.friend_accepted"));
        assertThat(count("accept", "ok")).isEqualTo(1);
    }

    @Test
    void declineAndCancelGiveNoneAndTheirEventsMatchTheContract() {
        call(anna, s -> s::sendFriendRequest, ben);
        assertThat(call(ben, s -> s::declineFriendRequest, anna).getRelation()).isEqualTo(Relation.NONE);
        EventContract.assertValid("engagement.friend_request_declined", event("engagement.friend_request_declined"));

        UUID cara = customer("cara");
        call(anna, s -> s::sendFriendRequest, cara);
        assertThat(call(anna, s -> s::cancelFriendRequest, cara).getRelation()).isEqualTo(Relation.NONE);
        EventContract.assertValid("engagement.friend_request_cancelled", event("engagement.friend_request_cancelled"));

        assertThat(count("decline", "ok")).isEqualTo(1);
        assertThat(count("cancel", "ok")).isEqualTo(1);
    }

    @Test
    void theErrorsAsGrpcCodesAndTheirResults() {
        call(anna, s -> s::sendFriendRequest, ben);
        call(anna, s -> s::cancelFriendRequest, ben);

        assertThat(refused(ben, "CUSTOMER", s -> s::acceptFriendRequest, anna.toString()))
                .isEqualTo(Status.Code.FAILED_PRECONDITION);   // ALREADY_HANDLED
        assertThat(count("accept", "already_handled")).isEqualTo(1);

        call(anna, s -> s::sendFriendRequest, ben);
        sql.update("INSERT INTO user_counters (user_id, friends) VALUES (?, 500)"
                + " ON CONFLICT (user_id) DO UPDATE SET friends = 500", ben);
        assertThat(refused(ben, "CUSTOMER", s -> s::acceptFriendRequest, anna.toString()))
                .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);   // FRIEND_LIMIT
        assertThat(count("accept", "limit")).isEqualTo(1);

        assertThat(refused(ben, "CUSTOMER", s -> s::declineFriendRequest, "not-a-uuid"))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(ben, "CUSTOMER", s -> s::cancelFriendRequest, Ids.newId().toString()))
                .isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(count("cancel", "already_handled")).isEqualTo(1);
    }

    @Test
    void onlyACustomerMayAnswer() {
        call(anna, s -> s::sendFriendRequest, ben);

        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            assertThat(refused(ben, role, s -> s::acceptFriendRequest, anna.toString()))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(ben, role, s -> s::declineFriendRequest, anna.toString()))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(anna, role, s -> s::cancelFriendRequest, ben.toString()))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(null, null, s -> s::acceptFriendRequest, anna.toString()))
                .isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(sql.queryForObject("SELECT status FROM friend_pairs", String.class)).isEqualTo("PENDING");
    }

    @Test
    void aDeadlockIsKnownByItsSqlStateAtAnyDepth() {
        SQLException deadlock = new SQLException("deadlock detected", "40P01");
        assertThat(EngagementGrpcService.deadlock(new PessimisticLockingFailureException("x", deadlock))).isTrue();
        assertThat(EngagementGrpcService.deadlock(new RuntimeException(new RuntimeException(deadlock)))).isTrue();
        assertThat(EngagementGrpcService.deadlock(new PessimisticLockingFailureException("x",
                new SQLException("lock timeout", "55P03")))).isFalse();
        assertThat(EngagementGrpcService.deadlock(new IllegalStateException())).isFalse();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID customer(String username) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, first_name, last_name, version, status,"
                + " status_version) VALUES (?, 'CUSTOMER', ?, ?, 'Doe', 1, 'ACTIVE', 1)", id, username, username);
        return id;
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

    /** One of the stub's IdRequest → RelationState methods. */
    interface Method extends Function<EngagementServiceBlockingStub, Function<IdRequest, RelationState>> {
    }

    RelationState call(UUID customer, Method method, UUID other) {
        return method.apply(stub(customer, "CUSTOMER")).apply(IdRequest.newBuilder().setId(other.toString()).build());
    }

    Status.Code refused(UUID user, String role, Method method, String id) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> method.apply(stub(user, role))
                .apply(IdRequest.newBuilder().setId(id).build())).getStatus().getCode();
    }

    double count(String action, String result) {
        var counter = meters.find(EngagementGrpcService.ANSWERS_METRIC).tag("action", action).tag("result", result)
                .counter();
        return counter == null ? 0 : counter.count();
    }

    /** The outbox row of the type as the relay sends it: the Envelope with its payload. */
    String event(String type) {
        return sql.queryForObject("SELECT json_build_object('eventId', id, 'type', type, 'schemaVersion', schema_version,"
                + " 'occurredAt', to_char(occurred_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'),"
                + " 'aggregateId', aggregate_id, 'aggregateVersion', aggregate_version, 'payload', payload)::text"
                + " FROM outbox WHERE type = ?", String.class, type);
    }
}
