package com.sparta.account.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.Me;
import com.sparta.contracts.common.v1.Empty;
import com.sparta.contracts.test.EventContract;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.AccessTest;
import com.sparta.platform.testing.ApiTest;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;

/**
 * AccountService/AcceptContentRights (GraphQL acceptContentRights) on a whole Account with PostgreSQL and Redis
 * (ACC-22 AC-1 to AC-4, the account.content_rights_accepted contract test, a repeat, a vendor no longer active, the
 * log). The same settings as {@link ProfileApiTest}, so they share one application.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + ProfileApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ContentRightsApiTest {

    static final ObjectMapper JSON = new ObjectMapper();

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redisContainer = TestRedis.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
    }

    static StringRedisTemplate redis;

    @BeforeAll
    static void connectRedis() {
        redis = TestRedis.template(redisContainer);
    }

    @AfterAll
    static void disconnectRedis() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @Autowired
    JdbcTemplate sql;

    ManagedChannel channel;

    @BeforeEach
    void connect() {
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM users");
        channel = InProcessChannelBuilder.forName(ProfileApiTest.SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-1: a new vendor ──────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/GetMe")
    void ac1_aNewVendorMustAcceptTheContentRights() {
        UUID kim = vendor("Kim Films");

        Me me = as(kim, "VENDOR").getMe(Empty.getDefaultInstance());

        assertThat(me.getMustAcceptContentRights()).isTrue();
        assertThat(me.getVendorName()).isEqualTo("Kim Films");
    }

    // ── AC-2: the vendor accepts ────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/AcceptContentRights")
    @ApiTest("Mutation.acceptContentRights")
    @ApiTest("account.content_rights_accepted")
    @AccessTest(value = "Mutation.acceptContentRights", role = "VENDOR")
    void ac2_acceptingSetsTheDate_MeSaysSo_andTheEventIsInTheOutboxWithTheNewVersion() throws Exception {
        UUID kim = vendor("Kim Films");
        Instant before = Instant.now().minusSeconds(5);

        Me reply = accept(kim);

        assertThat(reply.getMustAcceptContentRights()).isFalse();
        assertThat(reply.getId()).isEqualTo(kim.toString());
        assertThat(as(kim, "VENDOR").getMe(Empty.getDefaultInstance()).getMustAcceptContentRights()).isFalse();
        Timestamp at = sql.queryForObject("SELECT rights_accepted_at FROM users WHERE id = ?", Timestamp.class, kim);
        assertThat(at.toInstant()).isBetween(before, Instant.now().plus(Duration.ofSeconds(5)));
        assertThat(version(kim)).isEqualTo(1);

        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox");
        assertThat(event).containsEntry("destination", "topic:sparta-account-events")
                .containsEntry("type", "account.content_rights_accepted").containsEntry("schema_version", 1)
                .containsEntry("aggregate_id", kim).containsEntry("aggregate_version", 1L);
        EventContract.assertValid("account.content_rights_accepted", envelope(event));
        assertThat(JSON.readTree(event.get("payload").toString()))
                .isEqualTo(JSON.readTree("{\"userId\":\"" + kim + "\"}"));
    }

    // ── AC-3: twice ─────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac3_twoAcceptsAtOnce_bothSayAccepted_oneEvent_oneVersion() throws Exception {
        UUID kim = vendor("Kim Films");

        for (Object result : atOnce(() -> accept(kim), () -> accept(kim))) {
            assertThat(result).isInstanceOf(Me.class);
            assertThat(((Me) result).getMustAcceptContentRights()).isFalse();
        }

        assertThat(outboxRows()).isEqualTo(1);
        assertThat(version(kim)).isEqualTo(1);
    }

    @Test
    void acceptingAgainLaterChangesNothing_noEvent_theSameDate() {
        UUID kim = vendor("Kim Films");
        accept(kim);
        Timestamp first = sql.queryForObject("SELECT rights_accepted_at FROM users WHERE id = ?", Timestamp.class,
                kim);

        Me again = accept(kim);

        assertThat(again.getMustAcceptContentRights()).isFalse();
        assertThat(outboxRows()).isEqualTo(1);
        assertThat(version(kim)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT rights_accepted_at FROM users WHERE id = ?", Timestamp.class, kim))
                .isEqualTo(first);
    }

    // ── AC-4: only vendors ──────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/AcceptContentRights")
    @AccessTest(value = "Mutation.acceptContentRights", role = "CUSTOMER")
    void ac4_aCustomerIsForbidden_andNothingChanges() {
        UUID mia = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, 'mia_k', 'Mia', 'Kim')", mia, email(mia));

        StatusRuntimeException e = call(mia, "CUSTOMER");

        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(GrpcErrorMapper.toException(e).code()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(version(mia)).isZero();
        assertThat(sql.queryForObject("SELECT rights_accepted_at FROM users WHERE id = ?", Timestamp.class, mia))
                .isNull();
        assertThat(outboxRows()).isZero();
    }

    @Test
    @AccessTest(value = "Mutation.acceptContentRights", role = "SUPER_ADMIN")
    void theSuperAdminIsForbidden() {
        UUID admin = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email) VALUES (?, 'SUPER_ADMIN', 'ACTIVE', ?)", admin,
                email(admin));

        StatusRuntimeException e = call(admin, "SUPER_ADMIN");

        assertThat(GrpcErrorMapper.toException(e).code()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(outboxRows()).isZero();
    }

    @Test
    @ApiTest("AccountService/AcceptContentRights")
    @AccessTest(value = "Mutation.acceptContentRights", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        vendor("Kim Films");

        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class,
                () -> AccountServiceGrpc.newBlockingStub(channel).acceptContentRights(Empty.getDefaultInstance()));

        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    @Test
    void aSuspendedVendorIsUnauthenticated_andNothingIsSaved() {
        UUID kim = vendor("Kim Films");
        sql.update("UPDATE users SET status = 'SUSPENDED', version = version + 1 WHERE id = ?", kim);

        StatusRuntimeException e = call(kim, "VENDOR");

        assertThat(GrpcErrorMapper.toException(e).code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(sql.queryForObject("SELECT rights_accepted_at FROM users WHERE id = ?", Timestamp.class, kim))
                .isNull();
        assertThat(outboxRows()).isZero();
    }

    // ── the log ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void theFirstAcceptIsLoggedWithTheVendor_aRepeatIsNot(CapturedOutput output) {
        UUID kim = vendor("Kim Films");

        accept(kim);
        int once = count(output.getAll(), "vendor.rights_accepted");
        accept(kim);

        assertThat(once).isPositive();
        assertThat(count(output.getAll(), "vendor.rights_accepted")).isEqualTo(once);
        assertThat(output.getAll()).contains("\"vendorId\":\"" + kim + "\"").doesNotContain(email(kim));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private AccountServiceGrpc.AccountServiceBlockingStub as(UUID userId, String role) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private Me accept(UUID vendorId) {
        return as(vendorId, "VENDOR").acceptContentRights(Empty.getDefaultInstance());
    }

    private StatusRuntimeException call(UUID userId, String role) {
        return catchThrowableOfType(StatusRuntimeException.class,
                () -> as(userId, role).acceptContentRights(Empty.getDefaultInstance()));
    }

    /** Runs both at the same moment; each result is a Me or the exception it ended with. */
    private static List<Object> atOnce(Supplier<Me> one, Supplier<Me> two)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (Supplier<Me> work : List.of(one, two)) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return work.get();
                    } catch (RuntimeException e) {
                        return e;
                    }
                }));
            }
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) {
            n++;
        }
        return n;
    }

    private long version(UUID id) {
        return sql.queryForObject("SELECT version FROM users WHERE id = ?", Long.class, id);
    }

    private long outboxRows() {
        return sql.queryForObject("SELECT count(*) FROM outbox", Long.class);
    }

    private static String email(UUID id) {
        return id.toString().substring(24) + "@example.test";
    }

    private UUID vendor(String name) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'ACTIVE', ?, ?)",
                id, email(id), name);
        return id;
    }

    private static String envelope(Map<String, Object> row) throws Exception {
        Map<String, Object> envelope = new HashMap<>();
        envelope.put("eventId", row.get("id").toString());
        envelope.put("type", row.get("type"));
        envelope.put("schemaVersion", row.get("schema_version"));
        envelope.put("occurredAt", ((Timestamp) row.get("occurred_at")).toInstant().toString());
        envelope.put("aggregateId", row.get("aggregate_id").toString());
        envelope.put("aggregateVersion", row.get("aggregate_version"));
        envelope.put("requestId", row.get("request_id") == null ? null : row.get("request_id").toString());
        ObjectNode json = JSON.valueToTree(envelope);
        json.set("payload", JSON.readTree(row.get("payload").toString()));
        return JSON.writeValueAsString(json);
    }
}
