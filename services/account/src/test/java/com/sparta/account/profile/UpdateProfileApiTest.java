package com.sparta.account.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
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
import org.testcontainers.DockerClientFactory;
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
import com.sparta.contracts.account.v1.UpdateProfileRequest;
import com.sparta.contracts.test.EventContract;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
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
import io.micrometer.core.instrument.MeterRegistry;

/**
 * AccountService/UpdateProfile (GraphQL updateProfile) on a whole Account with PostgreSQL and Redis (ACC-11 AC-2 to
 * AC-6, the account.renamed contract test, the field rules, the access tests, a down database, the log). The same
 * settings as {@link ProfileApiTest}, so both share one application.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + ProfileApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class UpdateProfileApiTest {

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

    @Autowired
    MeterRegistry meters;

    ManagedChannel channel;

    @BeforeEach
    void connect() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM users");
        channel = InProcessChannelBuilder.forName(ProfileApiTest.SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-2: a new free username ───────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/UpdateProfile")
    @ApiTest("Mutation.updateProfile")
    @ApiTest("account.renamed")
    @AccessTest(value = "Mutation.updateProfile", role = "CUSTOMER")
    void ac2_aNewUsernameShowsAtOnce_isInTheOutboxWithTheNewVersion_andTheOldOneIsFree() throws Exception {
        UUID mia = customer("mia_k", "Mia", "Kim");
        UUID leo = customer("leo_b", "Leo", "Brown");
        double before = updates("true");

        Me me = save(mia, "Mia", "Kim", "mia_new");

        assertThat(me.getUsername()).isEqualTo("mia_new");
        assertThat(me.getFirstName()).isEqualTo("Mia");
        assertThat(version(mia)).isEqualTo(1);
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox");
        assertThat(event).containsEntry("destination", "topic:sparta-account-events")
                .containsEntry("type", "account.renamed").containsEntry("schema_version", 1)
                .containsEntry("aggregate_id", mia).containsEntry("aggregate_version", 1L);
        EventContract.assertValid("account.renamed", envelope(event));
        assertThat(JSON.readTree(event.get("payload").toString())).isEqualTo(JSON.readTree("{\"userId\":\"" + mia
                + "\",\"username\":\"mia_new\",\"firstName\":\"Mia\",\"lastName\":\"Kim\",\"vendorName\":null,"
                + "\"role\":\"CUSTOMER\"}"));
        assertThat(event.get("payload").toString()).doesNotContain(email(mia));
        assertThat(updates("true")).isEqualTo(before + 1);

        assertThat(save(leo, "Leo", "Brown", "MIA_K").getUsername()).as("the old name, free at once")
                .isEqualTo("MIA_K");
    }

    @Test
    @ApiTest("AccountService/UpdateProfile")
    void changedNamesOnlyAreSavedAndSentToo() throws Exception {
        UUID mia = customer("mia_k", "Mia", "Kim");
        double before = updates("false");

        Me me = save(mia, "Mia-Rose", "Kim-Lee", "mia_k");

        assertThat(me.getFirstName()).isEqualTo("Mia-Rose");
        assertThat(me.getLastName()).isEqualTo("Kim-Lee");
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox");
        EventContract.assertValid("account.renamed", envelope(event));
        assertThat(updates("false")).isEqualTo(before + 1);
    }

    @Test
    void savingTheSameValuesWritesNothingAndSendsNothing() {
        UUID mia = customer("mia_k", "Mia", "Kim");
        double renamed = updates("true");
        double named = updates("false");

        Me me = save(mia, "  Mia ", "Kim", "mia_k");   // the same after CON-04's trimming

        assertThat(me.getFirstName()).isEqualTo("Mia");
        assertThat(version(mia)).isZero();
        assertThat(outboxRows()).isZero();
        assertThat(updates("true")).isEqualTo(renamed);
        assertThat(updates("false")).isEqualTo(named);
    }

    @Test
    void onlyOtherCapitalLettersIsAllowed_andSent() {
        UUID mia = customer("mia_k", "Mia", "Kim");
        hold("mia_K");   // even a hold can't stop the same user's own name (edge case: John → john)

        assertThat(save(mia, "Mia", "Kim", "Mia_K").getUsername()).isEqualTo("Mia_K");
        assertThat(outboxRows()).isEqualTo(1);
    }

    // ── AC-3: two users, the same new username at once ──────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/UpdateProfile")
    void ac3_twoUsersSavingTheSameNewUsernameAtOnce_oneWinsTheOtherIsTaken() throws Exception {
        for (int round = 0; round < 5; round++) {
            sql.update("DELETE FROM outbox");
            sql.update("DELETE FROM users");
            UUID a = customer("first_" + round, "Ann", "One");
            UUID b = customer("second_" + round, "Ben", "Two");
            String wanted = "wanted_" + round;

            List<Object> results = atOnce(() -> save(a, "Ann", "One", wanted), () -> save(b, "Ben", "Two", wanted));

            assertThat(results).filteredOn(Me.class::isInstance).hasSize(1);
            assertThat(results).filteredOn(SpartaException.class::isInstance).singleElement()
                    .satisfies(e -> assertTaken((SpartaException) e));
            assertThat(outboxRows()).isEqualTo(1);
        }
    }

    @Test
    @ApiTest("AccountService/UpdateProfile")
    void aUsernameOfAnotherAccountIsTaken_ignoringCapitalLetters() {
        customer("leo_b", "Leo", "Brown");
        UUID mia = customer("mia_k", "Mia", "Kim");

        assertTaken(error(() -> save(mia, "Mia", "Kim", "LEO_B")));
        assertThat(version(mia)).isZero();
        assertThat(outboxRows()).isZero();
    }

    // ── AC-4: two devices, different names: the later save wins ─────────────────────────────────────

    @Test
    @ApiTest("AccountService/UpdateProfile")
    void ac4_twoSavesOfDifferentNames_theLaterRemains_noVersionCheck() throws Exception {
        UUID mia = customer("mia_k", "Mia", "Kim");

        save(mia, "Phone", "Kim", "mia_k");
        Me later = save(mia, "Laptop", "Kim", "mia_k");

        assertThat(later.getFirstName()).isEqualTo("Laptop");
        assertThat(version(mia)).isEqualTo(2);
        assertThat(sql.queryForList("SELECT aggregate_version FROM outbox ORDER BY aggregate_version", Long.class))
                .containsExactly(1L, 2L);

        List<Object> both = atOnce(() -> save(mia, "Tablet", "Kim", "mia_k"), () -> save(mia, "Watch", "Kim", "mia_k"));
        assertThat(both).allMatch(Me.class::isInstance);   // neither refused by a version check
        assertThat(version(mia)).isEqualTo(4);
        assertThat(sql.queryForObject("SELECT first_name FROM users WHERE id = ?", String.class, mia))
                .isIn("Tablet", "Watch");
    }

    // ── AC-5: only customers ────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/UpdateProfile")
    @AccessTest(value = "Mutation.updateProfile", role = "VENDOR")
    void ac5_aVendorIsForbidden() {
        UUID vendor = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'ACTIVE', ?, ?)",
                vendor, email(vendor), "Kim Films");

        StatusRuntimeException e = call(vendor, "VENDOR", "Kim", "Films", "kim_films");

        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(GrpcErrorMapper.toException(e).code()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(version(vendor)).isZero();
    }

    @Test
    @AccessTest(value = "Mutation.updateProfile", role = "SUPER_ADMIN")
    void theSuperAdminIsForbidden() {
        UUID admin = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email) VALUES (?, 'SUPER_ADMIN', 'ACTIVE', ?)", admin,
                email(admin));

        StatusRuntimeException e = call(admin, "SUPER_ADMIN", "Ad", "Min", "the_admin");

        assertThat(GrpcErrorMapper.toException(e).code()).isEqualTo(ErrorCode.FORBIDDEN);
    }

    @Test
    @ApiTest("AccountService/UpdateProfile")
    @AccessTest(value = "Mutation.updateProfile", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        customer("mia_k", "Mia", "Kim");

        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class,
                () -> AccountServiceGrpc.newBlockingStub(channel).updateProfile(request("Mia", "Kim", "x_name")));

        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    @Test
    void aSuspendedCustomerIsUnauthenticated_andNothingIsSaved() {
        UUID mia = customer("mia_k", "Mia", "Kim");
        sql.update("UPDATE users SET status = 'SUSPENDED', version = version + 1 WHERE id = ?", mia);

        assertThat(error(() -> save(mia, "Mia", "Kim", "mia_new")).code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(outboxRows()).isZero();
    }

    // ── AC-6: held by a pending sign-up ─────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/UpdateProfile")
    void ac6_aUsernameHeldByAPendingSignupIsTaken_ignoringCapitalLetters() {
        UUID mia = customer("mia_k", "Mia", "Kim");
        hold("new_name");

        assertTaken(error(() -> save(mia, "Mia", "Kim", "NEW_Name")));
        assertThat(version(mia)).isZero();
        assertThat(outboxRows()).isZero();
    }

    // ── the field rules (FR-PF-02, CON-04 for gRPC text) ────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/UpdateProfile")
    void brokenFieldsAreFieldInvalidNamingTheFirst() {
        UUID mia = customer("mia_k", "Mia", "Kim");

        assertInvalid(mia, "", "Kim", "mia_k", "firstName");
        assertInvalid(mia, "   ", "Kim", "mia_k", "firstName");
        assertInvalid(mia, "M".repeat(51), "Kim", "mia_k", "firstName");
        assertInvalid(mia, "Mia\tRose", "Kim", "mia_k", "firstName");
        assertInvalid(mia, "Mia", "", "", "lastName");
        assertInvalid(mia, "Mia", "Kim", "", "username");
        assertInvalid(mia, "Mia", "Kim", "mk", "username");
        assertInvalid(mia, "Mia", "Kim", "m".repeat(31), "username");
        assertInvalid(mia, "Mia", "Kim", "mia-k", "username");
        assertInvalid(mia, "Mia", "Kim", "mia k", "username");
        assertThat(version(mia)).isZero();
    }

    @Test
    void textIsTrimmedAndNfc_andLengthsCountCharacters() {
        UUID mia = customer("mia_k", "Mia", "Kim");
        String fifty = "😀".repeat(50);   // 50 characters, 100 UTF-16 units

        Me me = save(mia, " Réne ", fifty, " mia_k2 ");   // a no-break space, e + a combining accent

        assertThat(me.getFirstName()).isEqualTo("Réne");
        assertThat(sql.queryForObject("SELECT first_name FROM users WHERE id = ?", String.class, mia))
                .isEqualTo("Réne");
        assertThat(me.getLastName()).isEqualTo(fifty);
        assertThat(me.getUsername()).isEqualTo("mia_k2");
    }

    // ── Account DB hanging ──────────────────────────────────────────────────────────────────────────

    /**
     * A database that hangs (paused: its connections stay open) ends the call at the caller's deadline, GraphQL's 2 s
     * (@timeout): the platform's socket backstop (PLT-01) is longer on purpose. A database that is down (connections
     * refused) is UNAVAILABLE SERVICE_UNAVAILABLE within the connect timeout: the platform's handler, tested there.
     */
    @Test
    void aHangingDatabaseEndsAtTheCallersDeadline() throws Exception {
        UUID mia = customer("mia_k", "Mia", "Kim");

        StatusRuntimeException e;
        long start = System.nanoTime();
        DockerClientFactory.instance().client().pauseContainerCmd(db.getContainerId()).exec();
        try {
            e = catchThrowableOfType(StatusRuntimeException.class, () -> as(mia, "CUSTOMER")
                    .withDeadlineAfter(2, TimeUnit.SECONDS).updateProfile(request("Mia", "Kim", "mia_new")));
        } finally {
            DockerClientFactory.instance().client().unpauseContainerCmd(db.getContainerId()).exec();
        }
        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(5000);

        // The server isn't stopped by the caller giving up: once the database answers, the save goes through, whole
        // (row and event together). Waited for here, so it can't reach the next test.
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (outboxRows() == 0 && System.nanoTime() < until) {
            Thread.sleep(100);
        }
        assertThat(sql.queryForObject("SELECT username FROM users WHERE id = ?", String.class, mia))
                .isEqualTo("mia_new");
        assertThat(outboxRows()).isEqualTo(1);
    }

    // ── the log ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void theLogNamesTheUser_neverTheNamesOrEmail(CapturedOutput output) {
        UUID mia = customer("mia_k", "Mia", "Kim");

        save(mia, "Zelda", "Quinn", "zq_name");

        assertThat(output.getAll()).contains("profile.updated").contains(mia.toString())
                .contains("\"usernameChanged\":true").doesNotContain("Zelda").doesNotContain("Quinn")
                .doesNotContain(email(mia));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private AccountServiceGrpc.AccountServiceBlockingStub as(UUID userId, String role) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private static UpdateProfileRequest request(String first, String last, String username) {
        return UpdateProfileRequest.newBuilder().setFirstName(first).setLastName(last).setUsername(username).build();
    }

    /** A customer's save; a refusal is thrown as the SPARTA error it carries. */
    private Me save(UUID userId, String first, String last, String username) {
        try {
            return as(userId, "CUSTOMER").updateProfile(request(first, last, username));
        } catch (StatusRuntimeException e) {
            throw GrpcErrorMapper.toException(e);
        }
    }

    private StatusRuntimeException call(UUID userId, String role, String first, String last, String username) {
        return catchThrowableOfType(StatusRuntimeException.class,
                () -> as(userId, role).updateProfile(request(first, last, username)));
    }

    private static SpartaException error(Runnable work) {
        return catchThrowableOfType(SpartaException.class, work::run);
    }

    private static void assertTaken(SpartaException e) {
        assertThat(e.code()).isEqualTo(ErrorCode.USERNAME_TAKEN);
        assertThat(e.field()).isEqualTo("username");
    }

    private void assertInvalid(UUID userId, String first, String last, String username, String field) {
        SpartaException e = error(() -> save(userId, first, last, username));
        assertThat(e.code()).as(field).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(e.field()).isEqualTo(field);
    }

    /** Runs both at the same moment; each result is a Me or the SpartaException it ended with. */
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
                    } catch (SpartaException e) {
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

    private void hold(String username) {
        redis.opsForValue().set("username:{" + username.toLowerCase(Locale.ROOT) + "}",
                UUID.randomUUID().toString());
    }

    private double updates(String renamed) {
        return meters.counter(ProfileService.METRIC, "renamed", renamed).count();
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

    private UUID customer(String username, String first, String last) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, ?, ?)", id, email(id), username, first, last);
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
