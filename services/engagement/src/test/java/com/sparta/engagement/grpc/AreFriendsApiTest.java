package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.Statement;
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

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.engagement.v1.AreFriendsRequest;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc.FriendServiceBlockingStub;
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
 * FriendService/AreFriends (ENG-06 AC-1 to AC-3, D224 a, D225 a) through gRPC on a whole Engagement with real
 * PostgreSQL. AC-4 (only chat's identity) is the mesh's: test_generate_policies.py checks its route.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + AreFriendsApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class AreFriendsApiTest {

    static final String SERVER = "engagement-are-friends-test";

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
        sql.update("DELETE FROM friend_pairs");
        sql.update("DELETE FROM user_counters");
        sql.update("DELETE FROM user_copy");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    @Test
    void ac1_friendsIsTrueBothWays() {
        UUID a = Ids.newId();
        UUID b = Ids.newId();
        pair(a, b, "FRIENDS");

        assertThat(areFriends(a, b)).isTrue();
        assertThat(areFriends(b, a)).isTrue();
    }

    @Test
    void idsWithTheFirstBitSetSortAsPostgresql() {
        UUID a = UUID.fromString("00000000-0000-7000-8000-000000000001");
        UUID b = UUID.fromString("f0000000-0000-7000-8000-000000000001");   // negative in Java's signed order
        pair(a, b, "FRIENDS");

        assertThat(areFriends(a, b)).isTrue();
        assertThat(areFriends(b, a)).isTrue();
    }

    @Test
    void ac2_everythingElseIsFalse() {
        UUID a = Ids.newId();
        UUID b = Ids.newId();
        UUID c = Ids.newId();
        pair(a, b, "PENDING");
        sql.update("INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status, declined_at)"
                + " VALUES (?, ?, ?, ?, 'DECLINED', now())", Ids.newId(), lo(a, c), hi(a, c), a);

        assertThat(areFriends(a, b)).isFalse();   // pending
        assertThat(areFriends(b, a)).isFalse();
        assertThat(areFriends(a, c)).isFalse();   // declined
        assertThat(areFriends(b, c)).isFalse();   // no row
        assertThat(areFriends(a, a)).isFalse();   // the same id twice
        assertThat(areFriends(Ids.newId(), Ids.newId())).isFalse();   // unknown ids
    }

    @Test
    void ac3_aFriendRemovedAMomentAgoIsAlreadyFalse() {
        UUID a = customer("anna");
        UUID b = customer("ben");
        pair(a, b, "FRIENDS");
        sql.update("INSERT INTO user_counters (user_id, friends) VALUES (?, 1), (?, 1)", a, b);
        assertThat(areFriends(a, b)).isTrue();

        Metadata user = new Metadata();
        user.put(CallerContext.USER_ID, a.toString());
        user.put(CallerContext.USER_ROLE, "CUSTOMER");
        EngagementServiceGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(user))
                .removeFriend(IdRequest.newBuilder().setId(b.toString()).build());

        assertThat(areFriends(a, b)).isFalse();
        assertThat(areFriends(b, a)).isFalse();
    }

    @Test
    void idsMustBeUuids() {
        UUID a = Ids.newId();

        assertThat(refused(() -> stub(null).areFriends(request("nope", a.toString()))))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> stub(null).areFriends(request(a.toString(), "")))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void aCallForAUserIsNotAServiceCall() {
        UUID a = Ids.newId();
        UUID b = Ids.newId();
        pair(a, b, "FRIENDS");

        for (String role : new String[] {"CUSTOMER", "SUPER_ADMIN"}) {
            Metadata user = new Metadata();
            user.put(CallerContext.USER_ID, a.toString());
            user.put(CallerContext.USER_ROLE, role);
            assertThat(refused(() -> stub(user).areFriends(request(a.toString(), b.toString()))))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        Metadata roleOnly = new Metadata();   // CallerContext keeps a role only with a user: no user, a service call
        roleOnly.put(CallerContext.USER_ROLE, "CUSTOMER");
        assertThat(stub(roleOnly).areFriends(request(a.toString(), b.toString())).getFriends()).isTrue();
    }

    @Test
    void aSlowDatabaseIsUnavailableWithinTheBound() throws Exception {
        UUID a = Ids.newId();
        UUID b = Ids.newId();
        pair(a, b, "FRIENDS");

        try (Connection locker = dataSource.getConnection()) {
            locker.setAutoCommit(false);
            try (Statement lock = locker.createStatement()) {
                lock.execute("LOCK TABLE friend_pairs IN ACCESS EXCLUSIVE MODE");   // the lookup must wait
            }
            long start = System.nanoTime();
            assertThat(refused(() -> areFriends(a, b))).isEqualTo(Status.Code.UNAVAILABLE);
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertThat(millis).isBetween(450L, 3_000L);   // the 500 ms bound, not a hang
            locker.rollback();
        }
        assertThat(areFriends(a, b)).isTrue();
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    void pair(UUID a, UUID b, String status) {
        sql.update("INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status, friends_since)"
                + " VALUES (?, ?, ?, ?, ?, CASE WHEN ? = 'FRIENDS' THEN now() END)",
                Ids.newId(), lo(a, b), hi(a, b), a, status, status);
    }

    static UUID lo(UUID a, UUID b) {
        return FriendStore.before(a, b) ? a : b;
    }

    static UUID hi(UUID a, UUID b) {
        return FriendStore.before(a, b) ? b : a;
    }

    UUID customer(String username) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO user_copy (user_id, role, username, first_name, last_name, version, status,"
                + " status_version) VALUES (?, 'CUSTOMER', ?, 'F', 'L', 1, 'ACTIVE', 1)", id, username);
        return id;
    }

    boolean areFriends(UUID a, UUID b) {
        return stub(null).areFriends(request(a.toString(), b.toString())).getFriends();
    }

    static AreFriendsRequest request(String a, String b) {
        return AreFriendsRequest.newBuilder().setUserA(a).setUserB(b).build();
    }

    FriendServiceBlockingStub stub(Metadata headers) {
        FriendServiceBlockingStub stub = FriendServiceGrpc.newBlockingStub(channel);
        return headers == null ? stub : stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }
}
