package com.sparta.account.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.within;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountChanged;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.CreateVendorRequest;
import com.sparta.contracts.account.v1.InviteStatus;
import com.sparta.contracts.account.v1.ReactivateAccountRequest;
import com.sparta.contracts.account.v1.SuspendAccountRequest;
import com.sparta.contracts.account.v1.Vendor;
import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.Role;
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
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ses.SesClient;

/**
 * AccountService/CreateVendor and ResendVendorInvite (GraphQL createVendor, resendVendorInvite) on a whole Account
 * with PostgreSQL, Redis and LocalStack SES (ACC-15 AC-1, AC-2, AC-3, AC-6, AC-7, the field rules, the access tests
 * per role, and nothing secret logged). The emails are read back from LocalStack; each test uses its own names.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + CreateVendorApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class CreateVendorApiTest {

    static final String SERVER = "account-create-vendor-test";
    static final String FROM = "no-reply@sparta.test";
    static final String LINK = "https://app.sparta.example/invite#token=";
    static final ObjectMapper JSON = new ObjectMapper();

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redisContainer = TestRedis.create();

    @Container
    static LocalStackContainer aws = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
        registry.add("spring.cloud.aws.endpoint", () -> aws.getEndpoint().toString());
        registry.add("spring.cloud.aws.region.static", aws::getRegion);
    }

    static StringRedisTemplate redis;

    @BeforeAll
    static void connect() {
        redis = TestRedis.template(redisContainer);
        try (SesClient ses = SesClient.builder().endpointOverride(aws.getEndpoint()).region(Region.of(aws.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build()) {
            ses.verifyEmailIdentity(v -> v.emailAddress(FROM));   // PLT-02 does this on kind
        }
    }

    @AfterAll
    static void disconnect() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    MeterRegistry meters;

    @Autowired
    InviteService invites;

    ManagedChannel channel;
    UUID admin;

    @BeforeEach
    void anAdmin() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM action_log");
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM users");
        admin = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email) VALUES (?, 'SUPER_ADMIN', 'ACTIVE', ?)", admin,
                unique("admin"));
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void closeChannel() {
        channel.shutdownNow();
    }

    // ── AC-1: an INVITED vendor, one SENT link, the email, account.created, one log row ─────────────

    @Test
    @ApiTest("AccountService/CreateVendor")
    @ApiTest("Mutation.createVendor")
    @AccessTest(value = "Mutation.createVendor", role = "SUPER_ADMIN")
    void ac1_aVendorIsInvitedLoggedAnnouncedAndEmailedASingleLink() throws Exception {
        String email = unique("ac1");
        String name = "Code Club " + Ids.newId().toString().substring(0, 8);
        double sent = count("sent");

        Vendor vendor = asAdmin().createVendor(create(Ids.newId(), "  " + name + " ", email.toUpperCase()));

        assertThat(vendor.getVendorName()).isEqualTo(name);
        assertThat(vendor.getEmail()).isEqualTo(email);   // kept in lower case
        assertThat(vendor.getStatus()).isEqualTo(AccountStatus.INVITED);
        assertThat(vendor.getInviteStatus()).isEqualTo(InviteStatus.SENT);
        assertThat(vendor.hasCreatedAt()).isTrue();
        UUID id = UUID.fromString(vendor.getId());
        assertThat(sql.queryForMap("SELECT role, status, vendor_name, password_hash FROM users WHERE id = ?", id))
                .containsEntry("role", "VENDOR").containsEntry("status", "INVITED")
                .containsEntry("vendor_name", name).containsEntry("password_hash", null);
        Map<String, Object> invite = sql.queryForMap("SELECT status, token_hash, "
                + "extract(epoch FROM expires_at - created_at) AS ttl FROM vendor_invites WHERE user_id = ?", id);
        assertThat(invite).containsEntry("status", "SENT");
        assertThat(((Number) invite.get("ttl")).doubleValue()).isCloseTo(48 * 3600, within(60.0));   // 48 hours
        String token = tokenIn(onlyEmailTo(email));
        assertThat(RefreshTokens.isWellFormed(token)).isTrue();
        assertThat(invite.get("token_hash")).isEqualTo(RefreshTokens.hash(token));   // the emailed link is the stored one
        assertThat(sql.queryForMap("SELECT actor_id, target_role, action FROM action_log WHERE target_id = ?", id))
                .containsEntry("actor_id", admin).containsEntry("target_role", "VENDOR")
                .containsEntry("action", "CREATE_VENDOR");
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox");
        assertThat(event).containsEntry("type", "account.created").containsEntry("aggregate_id", id)
                .containsEntry("aggregate_version", 0L);
        EventContract.assertValid("account.created", envelope(event));
        assertThat(JSON.readTree(event.get("payload").toString())).isEqualTo(JSON.readTree("{\"userId\":\"" + id
                + "\",\"username\":null,\"firstName\":null,\"lastName\":null,\"vendorName\":\"" + name
                + "\",\"role\":\"VENDOR\"}"));
        assertThat(count("sent")).isEqualTo(sent + 1);
    }

    // ── AC-2: a channel name is unique forever, ignoring capital letters ──────────────────────────────

    @Test
    @ApiTest("AccountService/CreateVendor")
    void ac2_aRemovedVendorsNameIsStillTakenInAnyCaseAndATakenEmailIsRefused() throws Exception {
        String taken = "Code Club " + Ids.newId().toString().substring(0, 8);
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'REMOVED', ?, ?)",
                Ids.newId(), unique("removed"), taken);
        String customer = unique("customer");
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Ann', 'Lee')", Ids.newId(), customer,
                "u" + Ids.newId().toString().substring(0, 8));

        SpartaException name = error(() -> asAdmin().createVendor(create(Ids.newId(), taken.toLowerCase(),
                unique("ac2"))));
        SpartaException email = error(() -> asAdmin().createVendor(create(Ids.newId(), "Other Club",
                customer.toUpperCase())));

        assertThat(name.code()).isEqualTo(ErrorCode.VENDOR_NAME_TAKEN);
        assertThat(name.field()).isEqualTo("vendorName");
        assertThat(email.code()).isEqualTo(ErrorCode.EMAIL_ALREADY_REGISTERED);
        assertThat(email.field()).isEqualTo("email");
        assertThat(sql.queryForObject("SELECT count(*) FROM vendor_invites", Long.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isZero();
    }

    // ── AC-3: SES down → EMAIL_UNAVAILABLE with vendorId; the link EXPIRED; resend works later ────────

    @Test
    @ApiTest("AccountService/CreateVendor")
    @ApiTest("AccountService/ResendVendorInvite")
    void ac3_sesDownKeepsTheVendorExpiresTheLinkAndAResendLaterSendsANewOne() throws Exception {
        String email = unique("ac3");
        double failed = count("email_failed");
        SpartaException down;
        pause(aws);
        try {
            down = error(() -> asAdmin().createVendor(create(Ids.newId(), "Down Club " + Ids.newId()
                    .toString().substring(0, 8), email)));
        } finally {
            unpause(aws);
        }

        assertThat(down.code()).isEqualTo(ErrorCode.EMAIL_UNAVAILABLE);
        UUID id = UUID.fromString(String.valueOf(down.details().get("vendorId")));
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, id)).isEqualTo("INVITED");
        assertThat(sql.queryForList("SELECT status FROM vendor_invites WHERE user_id = ?", String.class, id))
                .containsExactly("EXPIRED");
        assertThat(count("email_failed")).isEqualTo(failed + 1);

        Vendor resent = asAdmin().resendVendorInvite(IdRequest.newBuilder().setId(id.toString()).build());

        assertThat(resent.getInviteStatus()).isEqualTo(InviteStatus.SENT);
        String sentRow = sql.queryForObject("SELECT token_hash FROM vendor_invites WHERE user_id = ? "
                + "AND status = 'SENT'", String.class, id);
        assertThat(emailsTo(email)).extracting(CreateVendorApiTest::tokenIn).map(RefreshTokens::hash)
                .contains(sentRow);   // the paused SES may still deliver the first email later: its link is EXPIRED
    }

    // ── AC-6: a resend ends the old link ──────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ResendVendorInvite")
    @ApiTest("Mutation.resendVendorInvite")
    @AccessTest(value = "Mutation.resendVendorInvite", role = "SUPER_ADMIN")
    void ac6_aResendEndsTheOldLinkSendsANewOneAndIsLogged() throws Exception {
        String email = unique("ac6");
        Vendor vendor = asAdmin().createVendor(create(Ids.newId(), "Six Club " + Ids.newId().toString()
                .substring(0, 8), email));
        String first = RefreshTokens.hash(tokenIn(onlyEmailTo(email)));

        Vendor resent = asAdmin().resendVendorInvite(IdRequest.newBuilder().setId(vendor.getId()).build());

        assertThat(resent.getId()).isEqualTo(vendor.getId());
        assertThat(resent.getInviteStatus()).isEqualTo(InviteStatus.SENT);
        assertThat(sql.queryForObject("SELECT status FROM vendor_invites WHERE token_hash = ?", String.class, first))
                .isEqualTo("EXPIRED");
        List<JsonNode> emails = emailsTo(email);
        assertThat(emails).hasSize(2);
        String second = RefreshTokens.hash(tokenIn(emails.get(1)));
        assertThat(sql.queryForObject("SELECT status FROM vendor_invites WHERE token_hash = ?", String.class, second))
                .isEqualTo("SENT");
        assertThat(sql.queryForList("SELECT action FROM action_log ORDER BY created_at", String.class))
                .containsExactly("CREATE_VENDOR", "RESEND_INVITE");
    }

    // ── ACC-16 AC-4: an INVITED vendor suspended, then reactivated, is INVITED and a new link works ──

    @Test
    @ApiTest("AccountService/ResendVendorInvite")
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("AccountService/ReactivateAccount")
    void acc16Ac4_aSuspendedInvitedVendorReactivatedIsInvitedAndANewLinkSetsThePassword() throws Exception {
        String email = unique("acc16ac4");
        Vendor vendor = asAdmin().createVendor(create(Ids.newId(), "Four Club " + Ids.newId().toString()
                .substring(0, 8), email));
        String first = tokenIn(onlyEmailTo(email));
        asAdmin().suspendAccount(SuspendAccountRequest.newBuilder().setAccountId(vendor.getId())
                .setReason("checking the films").setExpectedRole(Role.VENDOR).build());
        assertThat(catchThrowableOfType(SpartaException.class, () -> invites.inspect(first)).code())
                .isEqualTo(ErrorCode.INVITE_EXPIRED);   // no link while suspended
        assertThat(error(() -> resend(vendor.getId())).code()).isEqualTo(ErrorCode.INVALID_STATE);

        AccountChanged back = asAdmin().reactivateAccount(ReactivateAccountRequest.newBuilder()
                .setAccountId(vendor.getId()).setExpectedRole(Role.VENDOR).build());
        assertThat(back.getStatus()).isEqualTo(AccountStatus.INVITED);
        Vendor resent = resend(vendor.getId());

        assertThat(resent.getStatus()).isEqualTo(AccountStatus.INVITED);
        assertThat(resent.getInviteStatus()).isEqualTo(InviteStatus.SENT);
        List<JsonNode> emails = emailsTo(email);
        assertThat(emails).hasSize(2);
        String second = tokenIn(emails.get(1));
        assertThat(catchThrowableOfType(SpartaException.class, () -> invites.inspect(first)).code())
                .isEqualTo(ErrorCode.INVITE_EXPIRED);   // the resend ended the old link
        assertThat(invites.accept(second, "Secret12", "Secret12").refreshToken()).isNotBlank();
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?::uuid", String.class, vendor.getId()))
                .isEqualTo("ACTIVE");
        assertThat(sql.queryForList("SELECT action FROM action_log ORDER BY created_at", String.class))
                .containsExactly("CREATE_VENDOR", "SUSPEND", "REACTIVATE", "RESEND_INVITE");
    }

    @Test
    @ApiTest("AccountService/ResendVendorInvite")
    void aResendIsOnlyForAnInvitedVendor() {
        UUID active = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name, password_hash) "
                + "VALUES (?, 'VENDOR', 'ACTIVE', ?, ?, 'x')", active, unique("active"), "Active " + active);
        UUID removed = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'REMOVED', ?, ?)",
                removed, unique("removed"), "Removed " + removed);

        assertThat(error(() -> resend(active.toString())).code()).isEqualTo(ErrorCode.INVALID_STATE);
        for (UUID id : new UUID[] {removed, admin, Ids.newId()}) {
            assertThat(error(() -> resend(id.toString())).code()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        SpartaException bad = error(() -> resend("not-an-id"));
        assertThat(bad.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(bad.field()).isEqualTo("id");
        assertThat(sql.queryForObject("SELECT count(*) FROM vendor_invites", Long.class)).isZero();
    }

    // ── AC-7: the same idempotency key twice → one vendor, the same reply ────────────────────────────

    @Test
    @ApiTest("AccountService/CreateVendor")
    void ac7_theSameKeyTwiceGivesOneVendorAndTheSameReply() throws Exception {
        UUID key = Ids.newId();
        String email = unique("ac7");
        String name = "Seven Club " + Ids.newId().toString().substring(0, 8);

        Vendor first = asAdmin().createVendor(create(key, name, email));
        Vendor again = asAdmin().createVendor(create(key, name, email));

        assertThat(again).isEqualTo(first);
        assertThat(sql.queryForObject("SELECT count(*) FROM users WHERE role = 'VENDOR'", Long.class)).isEqualTo(1);
        assertThat(emailsTo(email)).hasSize(1);
        assertThat(error(() -> asAdmin().createVendor(create(key, name + " 2", email))).code())
                .isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        SpartaException noKey = error(() -> asAdmin().createVendor(CreateVendorRequest.newBuilder()
                .setVendorName(name).setEmail(email).build()));
        assertThat(noKey.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(noKey.field()).isEqualTo("idempotency_key");
    }

    // ── the fields ────────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/CreateVendor")
    void aNameOutside2To50CharactersOrWithAControlCharacterOrABadEmailIsFieldInvalid() {
        for (String name : new String[] {"", "  ", "x", "x".repeat(51), "Code\tClub", "Code\u0000Club"}) {
            SpartaException e = error(() -> asAdmin().createVendor(create(Ids.newId(), name, unique("name"))));
            assertThat(e.code()).as(name).isEqualTo(ErrorCode.FIELD_INVALID);
            assertThat(e.field()).isEqualTo("vendorName");
        }
        for (String email : new String[] {"", "not-an-email", "a@b", "a".repeat(250) + "@example.test"}) {
            SpartaException e = error(() -> asAdmin().createVendor(create(Ids.newId(), "Field Club", email)));
            assertThat(e.code()).as(email).isEqualTo(ErrorCode.FIELD_INVALID);
            assertThat(e.field()).isEqualTo("email");
        }
        assertThat(asAdmin().createVendor(create(Ids.newId(), "😀".repeat(50), unique("emoji"))).getVendorName())
                .isEqualTo("😀".repeat(50));   // 50 characters, not 100 UTF-16 units
        assertThat(asAdmin().createVendor(create(Ids.newId(), "AB", unique("two"))).getVendorName()).isEqualTo("AB");
    }

    // ── who may call ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/CreateVendor")
    @ApiTest("AccountService/ResendVendorInvite")
    @AccessTest(value = "Mutation.createVendor", role = "CUSTOMER")
    @AccessTest(value = "Mutation.createVendor", role = "VENDOR")
    @AccessTest(value = "Mutation.resendVendorInvite", role = "CUSTOMER")
    @AccessTest(value = "Mutation.resendVendorInvite", role = "VENDOR")
    void aCustomerOrVendorIsForbidden() {
        for (String role : new String[] {"CUSTOMER", "VENDOR"}) {
            AccountServiceGrpc.AccountServiceBlockingStub caller = as(Ids.newId(), role);
            assertThat(error(() -> caller.createVendor(create(Ids.newId(), "Forbidden Club", unique("forbid"))))
                    .code()).isEqualTo(ErrorCode.FORBIDDEN);
            assertThat(error(() -> caller.resendVendorInvite(IdRequest.newBuilder().setId(Ids.newId().toString())
                    .build())).code()).isEqualTo(ErrorCode.FORBIDDEN);
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM users WHERE role = 'VENDOR'", Long.class)).isZero();
    }

    @Test
    @ApiTest("AccountService/CreateVendor")
    @ApiTest("AccountService/ResendVendorInvite")
    @AccessTest(value = "Mutation.createVendor", role = AccessTest.NO_TOKEN)
    @AccessTest(value = "Mutation.resendVendorInvite", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        AccountServiceGrpc.AccountServiceBlockingStub anonymous = AccountServiceGrpc.newBlockingStub(channel);

        assertThat(error(() -> anonymous.createVendor(create(Ids.newId(), "Nobody Club", unique("nobody")))).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(error(() -> anonymous.resendVendorInvite(IdRequest.newBuilder().setId(Ids.newId().toString())
                .build())).code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void theTokenTheLinkAndTheEmailAreNeverLogged(CapturedOutput output) throws Exception {
        String email = unique("logs");
        Vendor vendor = asAdmin().createVendor(create(Ids.newId(), "Log Club " + Ids.newId().toString()
                .substring(0, 8), email));
        resend(vendor.getId());

        assertThat(output.getAll()).contains("vendor.created").contains("vendor.invite_resent")
                .contains(vendor.getId());
        for (JsonNode sent : emailsTo(email)) {
            assertThat(output.getAll()).doesNotContain(tokenIn(sent)).doesNotContain(RefreshTokens.hash(tokenIn(sent)));
        }
        assertThat(output.getAll()).doesNotContain(email).doesNotContain(LINK);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private static CreateVendorRequest create(UUID key, String name, String email) {
        return CreateVendorRequest.newBuilder().setIdempotencyKey(key.toString()).setVendorName(name).setEmail(email)
                .build();
    }

    private Vendor resend(String id) {
        return asAdmin().resendVendorInvite(IdRequest.newBuilder().setId(id).build());
    }

    private AccountServiceGrpc.AccountServiceBlockingStub asAdmin() {
        return as(admin, "SUPER_ADMIN");
    }

    private AccountServiceGrpc.AccountServiceBlockingStub as(UUID userId, String role) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private static SpartaException error(Runnable call) {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class, call::run);
        assertThat(e).as("the call should fail").isNotNull();
        return GrpcErrorMapper.toException(e);
    }

    private double count(String result) {
        var counter = meters.find(VendorService.METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private static JsonNode onlyEmailTo(String to) throws Exception {
        List<JsonNode> sent = emailsTo(to);
        assertThat(sent).hasSize(1);
        return sent.get(0);
    }

    /** The token in an invite email's link. */
    private static String tokenIn(JsonNode email) {
        String text = email.path("Body").path("text_part").asText();
        assertThat(text).contains(LINK);
        return text.replaceAll("(?s).*" + java.util.regex.Pattern.quote(LINK) + "([A-Za-z0-9_-]+).*", "$1");
    }

    /** The emails LocalStack's SES sent to an address, oldest first. */
    private static List<JsonNode> emailsTo(String to) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            String all = http.send(HttpRequest.newBuilder(aws.getEndpoint().resolve("/_aws/ses")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            List<JsonNode> mine = new ArrayList<>();
            for (JsonNode message : JSON.readTree(all).path("messages")) {
                if (message.path("Destination").path("ToAddresses").toString().contains("\"" + to + "\"")) {
                    mine.add(message);
                }
            }
            return mine;
        }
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

    private static String unique(String test) {
        return test + "." + Ids.newId().toString().substring(24) + "@example.test";
    }

    private static void pause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
