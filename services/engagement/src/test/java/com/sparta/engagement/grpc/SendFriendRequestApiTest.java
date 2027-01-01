package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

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
import com.sparta.contracts.common.v1.PersonCard;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.ShareVideoRequest;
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
 * gRPC EngagementService/SendFriendRequest (ENG-03) as GraphQL calls it: the caller from the metadata (CUSTOMER only),
 * the reply, the errors as gRPC codes, the events against contracts/asyncapi/events.yaml (EventContract) and the
 * engagement_friend_requests_total metric by result.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + SendFriendRequestApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class SendFriendRequestApiTest {

    static final String SERVER = "engagement-friends-test";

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
        meters.find(EngagementGrpcService.REQUESTS_METRIC).counters().forEach(meters::remove);
        anna = customer("anna", "Anna");
        ben = customer("ben", "Ben");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    @Test
    void aCustomerSendsAndGetsTheRecipientsCard() {
        RelationState state = send(anna, "CUSTOMER", ben.toString());

        assertThat(state.getRelation()).isEqualTo(Relation.REQUEST_SENT);
        assertThat(state.getPerson()).isEqualTo(PersonCard.newBuilder().setId(ben.toString()).setUsername("ben")
                .setFirstName("Ben").setLastName("Doe").build());
        EventContract.assertValid("engagement.friend_requested", event("engagement.friend_requested"));
        assertThat(count("sent")).isEqualTo(1);
    }

    @Test
    void aRepeatIsRequestSentAgainAndAFriendIsFriends() {
        send(anna, "CUSTOMER", ben.toString());

        assertThat(send(anna, "CUSTOMER", " " + ben + " ").getRelation()).isEqualTo(Relation.REQUEST_SENT);
        assertThat(count("repeat")).isEqualTo(1);
        assertThat(send(ben, "CUSTOMER", anna.toString()).getRelation()).isEqualTo(Relation.FRIENDS);
        assertThat(count("crossed")).isEqualTo(1);
        EventContract.assertValid("engagement.friend_accepted", event("engagement.friend_accepted"));
        assertThat(send(anna, "CUSTOMER", ben.toString()).getRelation()).isEqualTo(Relation.FRIENDS);
        assertThat(count("repeat")).isEqualTo(2);
    }

    @Test
    void aCardWithoutNamesHasEmptyNames() {
        UUID noNames = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, version, status, status_version)"
                + " VALUES (?, 'CUSTOMER', 1, 'ACTIVE', 1)", noNames);

        PersonCard card = send(anna, "CUSTOMER", noNames.toString()).getPerson();

        assertThat(card.getUsername()).isEmpty();
        assertThat(card.getFirstName()).isEmpty();
        assertThat(card.getLastName()).isEmpty();
    }

    @Test
    void theErrorsAsGrpcCodesAndTheirResults() {
        sql.update("INSERT INTO user_counters (user_id, pending_sent) VALUES (?, 50)", anna);
        assertThat(refused(anna, "CUSTOMER", ben.toString())).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(count("limit")).isEqualTo(1);

        UUID cara = customer("cara", "Cara");
        sql.update("INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status, declined_at)"
                + " VALUES (?, least(?::uuid, ?::uuid), greatest(?::uuid, ?::uuid), ?, 'DECLINED', now())",
                Ids.newId(), ben, cara, ben, cara, ben);
        assertThat(refused(ben, "CUSTOMER", cara.toString())).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(count("declined_recently")).isEqualTo(1);

        assertThat(refused(anna, "CUSTOMER", Ids.newId().toString())).isEqualTo(Status.Code.NOT_FOUND);
        assertThat(refused(anna, "CUSTOMER", "not-a-uuid")).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(anna, "CUSTOMER", "")).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(count("sent")).isZero();
    }

    @Test
    void onlyACustomerMaySend() {
        assertThat(refused(anna, "VENDOR", ben.toString())).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(anna, "SUPER_ADMIN", ben.toString())).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refused(null, null, ben.toString())).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(sql.queryForObject("SELECT count(*) FROM friend_pairs", Integer.class)).isZero();
    }

    @Test
    void theMethodsOfLaterSpecsAreUnimplemented() {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class, () -> stub(anna, "CUSTOMER")
                .shareVideo(ShareVideoRequest.getDefaultInstance()));   // ENG-12
        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID customer(String username, String first) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, first_name, last_name, version, status,"
                + " status_version) VALUES (?, 'CUSTOMER', ?, ?, 'Doe', 1, 'ACTIVE', 1)", id, username, first);
        return id;
    }

    EngagementServiceGrpc.EngagementServiceBlockingStub stub(UUID user, String role) {
        EngagementServiceGrpc.EngagementServiceBlockingStub stub = EngagementServiceGrpc.newBlockingStub(channel);
        if (user == null) {
            return stub;
        }
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, user.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    RelationState send(UUID user, String role, String to) {
        return stub(user, role).sendFriendRequest(IdRequest.newBuilder().setId(to).build());
    }

    Status.Code refused(UUID user, String role, String to) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> send(user, role, to)).getStatus().getCode();
    }

    double count(String result) {
        var counter = meters.find(EngagementGrpcService.REQUESTS_METRIC).tag("result", result).counter();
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
