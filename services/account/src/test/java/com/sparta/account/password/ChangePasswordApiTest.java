package com.sparta.account.password;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.jwt.TestKeys;
import com.sparta.account.reset.ResetStore;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.SignupCodes;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.ChangePasswordRequest;
import com.sparta.contracts.account.v1.ChangePasswordResponse;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.contracts.video.v1.HasActiveUploadResponse;
import com.sparta.contracts.video.v1.VideoLookupServiceGrpc;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.grpc.client.ClientPolicies;
import com.sparta.platform.grpc.client.GrpcClients;
import com.sparta.platform.testing.AccessTest;
import com.sparta.platform.testing.ApiTest;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.restassured.response.Response;

/**
 * AccountService/ChangePassword (GraphQL changePassword) on a whole Account with PostgreSQL, Redis and a stand-in for
 * Video (ACC-12 AC-1 to AC-5, the access tests per role, every error, the metric and the logs). The real gRPC server
 * with the platform's interceptors and error handler is reached in memory; the calls carry x-user-id and x-user-role
 * as GraphQL sends them. The sessions come from real logins (REST), and their refreshes show which ones still work.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + ChangePasswordApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ChangePasswordApiTest {

    static final String SERVER = "account-change-password-test";
    static final String PASSWORD = "Secret12";
    static final String NEW_PASSWORD = "Newpass34";
    static final GrpcStub VIDEO = GrpcStub.of(VideoLookupServiceGrpc.class);

    /** The app's client to Video, with caller account's real policy, on the stand-in's channel. */
    @TestConfiguration
    static class VideoStandIn {

        @Bean(destroyMethod = "close")
        GrpcClients grpcClientsToTheStandIn() {
            return new GrpcClients("account", ClientPolicies.load(), target -> VIDEO.channel(),
                    new SimpleMeterRegistry());
        }
    }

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

    /** The test's own connection: the app's gives up after 200 ms (its setting), too short for a busy test machine. */
    static StringRedisTemplate redis;

    @BeforeAll
    static void connectRedis() {
        redis = TestRedis.template(redisContainer);
    }

    @AfterAll
    static void closeAll() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
        VIDEO.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate sql;

    @Autowired
    PasswordHasher passwords;

    @Autowired
    ResetStore resets;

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
        uploading(false);
        VIDEO.delay(VideoLookupServiceGrpc.getHasActiveUploadMethod(), Duration.ZERO);
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-1: the laptop gets new tokens, the phone is logged out, the email row is queued ─────────

    @Test
    @ApiTest("AccountService/ChangePassword")
    @ApiTest("Mutation.changePassword")
    @AccessTest(value = "Mutation.changePassword", role = "CUSTOMER")
    void ac1_theLaptopStaysInThePhoneIsLoggedOutAndTheEmailIsInTheOutbox() throws Exception {
        String email = unique("ac1");
        UUID mia = account("CUSTOMER", email);
        String laptop = login(email, PASSWORD, false);
        String phone = login(email, PASSWORD, true);
        Instant before = Instant.now();

        ChangePasswordResponse reply = as(mia, "CUSTOMER").changePassword(request(PASSWORD, NEW_PASSWORD, laptop));

        assertThat(Instant.ofEpochSecond(reply.getChangedAt().getSeconds(), reply.getChangedAt().getNanos()))
                .isBetween(before.minusSeconds(1), Instant.now());
        assertThat(reply.getAccessToken()).isNotEmpty();
        assertThat(refresh(reply.getRefreshToken()).statusCode()).isEqualTo(200);
        assertThat(refresh(phone).statusCode()).isEqualTo(401);
        assertThat(refresh(laptop).statusCode()).isEqualTo(401);   // its old token: the session is new
        assertThat(loginStatus(email, NEW_PASSWORD)).isEqualTo(200);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox WHERE destination = 'email:password_changed' "
                + "AND aggregate_id = ?", Long.class, mia)).isEqualTo(1);
    }

    @Test
    @ApiTest("AccountService/ChangePassword")
    void anotherUsersRefreshTokenGivesAPlainSessionAndLeavesTheirsAlone() {
        String email = unique("remember");
        UUID mia = account("CUSTOMER", email);
        String phone = login(email, PASSWORD, true);
        String other = unique("other");
        account("CUSTOMER", other);
        String othersPhone = login(other, PASSWORD, true);

        String kept = as(mia, "CUSTOMER").changePassword(request(PASSWORD, NEW_PASSWORD, phone)).getRefreshToken();
        String plain = as(mia, "CUSTOMER").changePassword(request(NEW_PASSWORD, "Newer567", othersPhone))
                .getRefreshToken();

        assertThat(refresh(kept).statusCode()).isEqualTo(401);   // ended by the second change
        assertThat(refresh(plain).jsonPath().getLong("refreshTokenExpiresInSec")).isEqualTo(1800);
        assertThat(refresh(othersPhone).statusCode()).isEqualTo(200);   // the other user's session is untouched
    }

    @Test
    @ApiTest("AccountService/ChangePassword")
    void aRememberMeSessionStaysRememberMe() {
        String email = unique("keep");
        UUID mia = account("CUSTOMER", email);
        String phone = login(email, PASSWORD, true);

        String next = as(mia, "CUSTOMER").changePassword(request(PASSWORD, NEW_PASSWORD, phone)).getRefreshToken();

        assertThat(refresh(next).jsonPath().getLong("refreshTokenExpiresInSec")).isEqualTo(2_592_000);
    }

    // ── AC-2: 5 wrong current passwords → locked, for a change and a login ──────────────────────────

    @Test
    @ApiTest("AccountService/ChangePassword")
    void ac2_fiveWrongCurrentPasswordsLockTheChangeAndTheLogin() {
        String email = unique("ac2");
        UUID mia = account("CUSTOMER", email);
        String laptop = login(email, PASSWORD, false);

        for (int i = 1; i <= 4; i++) {
            SpartaException wrong = error(mia, "CUSTOMER", request("Wrong123", NEW_PASSWORD, laptop));
            assertThat(wrong.code()).isEqualTo(ErrorCode.INVALID_CURRENT_PASSWORD);
            assertThat(wrong.field()).isEqualTo("currentPassword");
        }
        assertThat(error(mia, "CUSTOMER", request("Wrong123", NEW_PASSWORD, laptop)).code())
                .isEqualTo(ErrorCode.ACCOUNT_LOCKED);   // the 5th locks it

        SpartaException sixth = error(mia, "CUSTOMER", request(PASSWORD, NEW_PASSWORD, laptop));
        assertThat(sixth.code()).isEqualTo(ErrorCode.ACCOUNT_LOCKED);
        assertThat(((Number) sixth.details().get("retryAfterSec")).longValue()).isBetween(1L, 900L);
        assertThat(loginStatus(email, PASSWORD)).isEqualTo(429);
    }

    // ── AC-3: the same password ─────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ChangePassword")
    void ac3_theCurrentPasswordAsTheNewOneIsRefused() {
        String email = unique("ac3");
        UUID mia = account("CUSTOMER", email);
        String laptop = login(email, PASSWORD, false);

        SpartaException e = error(mia, "CUSTOMER", request(PASSWORD, PASSWORD, laptop));

        assertThat(e.code()).isEqualTo(ErrorCode.PASSWORD_SAME_AS_CURRENT);
        assertThat(e.field()).isEqualTo("newPassword");
        assertThat(refresh(laptop).statusCode()).isEqualTo(200);   // nothing ended
    }

    // ── AC-4: a vendor uploading ─────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ChangePassword")
    void ac4_aVendorWithAnUploadRunningCantChangeThePassword() {
        String email = unique("ac4");
        UUID vendor = account("VENDOR", email);
        String laptop = login(email, PASSWORD, false);
        uploading(true);

        SpartaException e = error(vendor, "VENDOR", request(PASSWORD, NEW_PASSWORD, laptop));

        assertThat(e.code()).isEqualTo(ErrorCode.UPLOAD_IN_PROGRESS);
        assertThat(loginStatus(email, PASSWORD)).isEqualTo(200);   // the password stays
    }

    @Test
    @ApiTest("AccountService/ChangePassword")
    @AccessTest(value = "Mutation.changePassword", role = "VENDOR")
    void aVendorWithoutAnUploadChangesThePassword() {
        String email = unique("vendor");
        UUID vendor = account("VENDOR", email);
        String laptop = login(email, PASSWORD, false);

        as(vendor, "VENDOR").changePassword(request(PASSWORD, NEW_PASSWORD, laptop));

        assertThat(loginStatus(email, NEW_PASSWORD)).isEqualTo(200);
    }

    @Test
    @ApiTest("AccountService/ChangePassword")
    void aVideoThatDoesntAnswerCountsAsNoUpload() {   // fail open, as logout (D22 a)
        String email = unique("slowvideo");
        UUID vendor = account("VENDOR", email);
        String laptop = login(email, PASSWORD, false);
        uploading(true);
        VIDEO.delay(VideoLookupServiceGrpc.getHasActiveUploadMethod(), Duration.ofMillis(1500));

        as(vendor, "VENDOR").changePassword(request(PASSWORD, NEW_PASSWORD, laptop));

        assertThat(loginStatus(email, NEW_PASSWORD)).isEqualTo(200);
    }

    @Test
    @ApiTest("AccountService/ChangePassword")
    @AccessTest(value = "Mutation.changePassword", role = "SUPER_ADMIN")
    void theSuperAdminChangesTheirPassword() {
        String email = unique("admin");
        UUID admin = account("SUPER_ADMIN", email);
        String laptop = login(email, PASSWORD, false);
        int videoCalls = VIDEO.calls(VideoLookupServiceGrpc.getHasActiveUploadMethod()).size();

        as(admin, "SUPER_ADMIN").changePassword(request(PASSWORD, NEW_PASSWORD, laptop));

        assertThat(loginStatus(email, NEW_PASSWORD)).isEqualTo(200);
        assertThat(VIDEO.calls(VideoLookupServiceGrpc.getHasActiveUploadMethod())).hasSize(videoCalls);   // no ask
    }

    // ── AC-5: a pending reset code stops working ────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ChangePassword")
    void ac5_aPendingResetCodeNoLongerWorks() {
        String email = unique("ac5");
        UUID mia = account("CUSTOMER", email);
        String laptop = login(email, PASSWORD, false);
        UUID resetId = Ids.newId();
        resets.start(resetId, email, mia, SignupCodes.hash(resetId, "123456"));

        as(mia, "CUSTOMER").changePassword(request(PASSWORD, NEW_PASSWORD, laptop));

        Response verify = given().port(port).contentType("application/json").body(Map.of("code", "123456"))
                .post("/v1/password-resets/" + resetId + "/verify");
        assertThat(verify.statusCode()).isEqualTo(404);
        assertThat(verify.jsonPath().getString("error.code")).isEqualTo("RESET_NOT_FOUND");
    }

    // ── each error ───────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ChangePassword")
    void badFieldsAreFieldInvalidOrMismatchAndCountNoFailure() {
        String email = unique("fields");
        UUID mia = account("CUSTOMER", email);
        String laptop = login(email, PASSWORD, false);

        assertField(error(mia, "CUSTOMER", request("", NEW_PASSWORD, laptop)), ErrorCode.FIELD_INVALID,
                "currentPassword");
        assertField(error(mia, "CUSTOMER", request(PASSWORD, "abc12345", laptop)), ErrorCode.FIELD_INVALID,
                "newPassword");
        assertField(error(mia, "CUSTOMER", ChangePasswordRequest.newBuilder().setCurrentPassword(PASSWORD)
                .setNewPassword(NEW_PASSWORD).setRefreshToken(laptop).build()), ErrorCode.FIELD_INVALID,
                "newPasswordConfirm");
        assertField(error(mia, "CUSTOMER", ChangePasswordRequest.newBuilder().setCurrentPassword(PASSWORD)
                .setNewPassword(NEW_PASSWORD).setNewPasswordConfirm("Newpass35").setRefreshToken(laptop).build()),
                ErrorCode.PASSWORD_MISMATCH, "newPasswordConfirm");
        assertField(error(mia, "CUSTOMER", request(PASSWORD, NEW_PASSWORD, "short")), ErrorCode.FIELD_INVALID,
                "refreshToken");
        assertField(error(mia, "CUSTOMER", request(PASSWORD, NEW_PASSWORD, "")), ErrorCode.FIELD_INVALID,
                "refreshToken");

        assertThat(redis.keys("fail:*")).isEmpty();
        assertThat(loginStatus(email, PASSWORD)).isEqualTo(200);
    }

    @Test
    @ApiTest("AccountService/ChangePassword")
    @AccessTest(value = "Mutation.changePassword", role = AccessTest.NO_TOKEN)
    void withoutAUserOrForASuspendedAccountIsUnauthenticated() {
        String email = unique("held");
        UUID held = account("CUSTOMER", email);
        String laptop = login(email, PASSWORD, false);
        sql.update("UPDATE users SET status = 'SUSPENDED', version = version + 1 WHERE id = ?", held);
        ChangePasswordRequest request = request(PASSWORD, NEW_PASSWORD, laptop);

        StatusRuntimeException noUser = catchThrowableOfType(StatusRuntimeException.class,
                () -> AccountServiceGrpc.newBlockingStub(channel).changePassword(request));
        assertThat(noUser.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(error(held, "CUSTOMER", request).code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(sql.queryForObject("SELECT password_changed_at IS NULL FROM users WHERE id = ?", Boolean.class,
                held)).isTrue();
    }

    // ── metric and logs ──────────────────────────────────────────────────────────────────────────────

    @Test
    void theMetricCountsEachResult() {
        double ok = count("ok");
        double wrong = count("invalid_current");
        double same = count("same_password");
        String email = unique("metric");
        UUID mia = account("CUSTOMER", email);
        String laptop = login(email, PASSWORD, false);

        error(mia, "CUSTOMER", request("Wrong123", NEW_PASSWORD, laptop));
        error(mia, "CUSTOMER", request(PASSWORD, PASSWORD, laptop));
        as(mia, "CUSTOMER").changePassword(request(PASSWORD, NEW_PASSWORD, laptop));

        assertThat(count("invalid_current")).isEqualTo(wrong + 1);
        assertThat(count("same_password")).isEqualTo(same + 1);
        assertThat(count("ok")).isEqualTo(ok + 1);
    }

    @Test
    void noPasswordTokenOrEmailIsLogged(CapturedOutput output) {
        String email = unique("logs");
        UUID mia = account("CUSTOMER", email);
        String laptop = login(email, PASSWORD, false);

        String next = as(mia, "CUSTOMER").changePassword(request(PASSWORD, NEW_PASSWORD, laptop)).getRefreshToken();

        assertThat(output.getAll()).contains("password.changed").contains(mia.toString())
                .doesNotContain(NEW_PASSWORD).doesNotContain(laptop).doesNotContain(next)
                .doesNotContain(RefreshTokens.hash(laptop)).doesNotContain(email);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private static ChangePasswordRequest request(String current, String newPassword, String refreshToken) {
        return ChangePasswordRequest.newBuilder().setCurrentPassword(current).setNewPassword(newPassword)
                .setNewPasswordConfirm(newPassword).setRefreshToken(refreshToken).build();
    }

    /** A stub whose calls carry the user and role, as GraphQL sends them. */
    private AccountServiceGrpc.AccountServiceBlockingStub as(UUID userId, String role) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    /** The call's error as the platform maps it back (code, field and details). */
    private SpartaException error(UUID userId, String role, ChangePasswordRequest request) {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class,
                () -> as(userId, role).changePassword(request));
        assertThat(e).as("the call should fail").isNotNull();
        return GrpcErrorMapper.toException(e);
    }

    private static void assertField(SpartaException e, ErrorCode code, String field) {
        assertThat(e.code()).isEqualTo(code);
        assertThat(e.field()).isEqualTo(field);
    }

    /** A real login; returns its refresh token. */
    private String login(String email, String password, boolean rememberMe) {
        return given().port(port).contentType("application/json")
                .body(Map.of("email", email, "password", password, "rememberMe", rememberMe))
                .post("/v1/auth/login").then().statusCode(200).extract().jsonPath().getString("refreshToken");
    }

    private int loginStatus(String email, String password) {
        return given().port(port).contentType("application/json")
                .body(Map.of("email", email, "password", password, "rememberMe", false))
                .post("/v1/auth/login").statusCode();
    }

    private Response refresh(String refreshToken) {
        return given().port(port).contentType("application/json")
                .body(Map.of("refreshToken", refreshToken, "active", true)).post("/v1/auth/refresh");
    }

    private UUID account(String role, String email) {
        UUID id = Ids.newId();
        String name = email.substring(0, email.indexOf('@')).replace('.', '_');
        switch (role) {
            case "CUSTOMER" -> sql.update("INSERT INTO users (id, role, status, email, username, first_name, "
                    + "last_name, password_hash) VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Ann', 'Lee', ?)", id, email,
                    name, passwords.hash(PASSWORD));
            case "VENDOR" -> sql.update("INSERT INTO users (id, role, status, email, vendor_name, password_hash, "
                    + "rights_accepted_at) VALUES (?, 'VENDOR', 'ACTIVE', ?, ?, ?, now())", id, email, "Films " + name,
                    passwords.hash(PASSWORD));
            default -> sql.update("INSERT INTO users (id, role, status, email, password_hash) "
                    + "VALUES (?, 'SUPER_ADMIN', 'ACTIVE', ?, ?)", id, email, passwords.hash(PASSWORD));
        }
        return id;
    }

    private double count(String result) {
        var counter = meters.find(PasswordChangeService.METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private static void uploading(boolean active) {
        VIDEO.answer(VideoLookupServiceGrpc.getHasActiveUploadMethod(),
                request -> HasActiveUploadResponse.newBuilder().setActive(active).build());
    }

    /** An address no other test uses, in lower case. */
    private static String unique(String test) {
        return test + "." + Ids.newId().toString().substring(24) + "@example.test";
    }
}
