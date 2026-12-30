package com.sparta.account.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.within;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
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
import com.sparta.account.bootstrap.SuperAdminBootstrap.Outcome;
import com.sparta.account.bootstrap.SuperAdminBootstrap.Refused;
import com.sparta.account.jwt.Role;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.login.LoginService;
import com.sparta.account.session.AuthTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.signup.TestRedis;
import com.sparta.account.vendor.InviteService;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ses.SesClient;

/**
 * The Super Admin's bootstrap (ACC-21 AC-1 to AC-5, a run after SES failed, the wrong set-ups, nothing secret logged)
 * on a whole Account with PostgreSQL, Redis and LocalStack SES. The emails are read back from LocalStack; each test
 * uses its own address. The bootstrap Job's runner is run with its exit kept, not with System.exit.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=account-bootstrap-test",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class SuperAdminBootstrapTest {

    static final String FROM = "no-reply@sparta.test";
    static final String LINK = "https://app.sparta.example/invite#token=";
    static final String PASSWORD = "Secret12";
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
    SuperAdminBootstrap bootstrap;

    @Autowired
    InviteService invites;

    @Autowired
    LoginService logins;

    @Autowired
    SessionService sessions;

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM action_log");
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM feedback");
        sql.update("DELETE FROM users");
    }

    // ── AC-1: an empty database ────────────────────────────────────────────────────────────────────

    @Test
    void ac1_anEmptyDatabase_oneInvitedSuperAdmin_oneSentLink_oneEmail_noEvent() throws Exception {
        String email = unique("ac1");
        Instant before = Instant.now();

        assertThat(bootstrap.run("  " + email.toUpperCase() + " ")).isEqualTo(Outcome.CREATED);

        Map<String, Object> admin = sql.queryForMap("SELECT id, status, email, password_hash, username, vendor_name "
                + "FROM users WHERE role = 'SUPER_ADMIN'");
        assertThat(admin).containsEntry("status", "INVITED").containsEntry("email", email)
                .containsEntry("password_hash", null).containsEntry("username", null).containsEntry("vendor_name", null);
        Map<String, Object> link = sql.queryForMap("SELECT user_id, status, expires_at FROM vendor_invites");
        assertThat(link).containsEntry("user_id", admin.get("id")).containsEntry("status", "SENT");
        assertThat(((Timestamp) link.get("expires_at")).toInstant())
                .isCloseTo(before.plus(48, ChronoUnit.HOURS), within(1, ChronoUnit.MINUTES));
        JsonNode sent = onlyEmailTo(email);
        assertThat(sent.path("Subject").asText()).isEqualTo("Set your SPARTA password");
        assertThat(text(sent)).contains("A SPARTA account has been created for you.").doesNotContain("channel");
        assertThat(tokenIn(sent)).hasSize(43);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isZero();
    }

    // ── AC-2: an ACTIVE Super Admin ────────────────────────────────────────────────────────────────

    @Test
    void ac2_anActiveOrSuspendedSuperAdmin_nothingChanges_andTheRunnerExits0(CapturedOutput output)
            throws Exception {
        for (String status : List.of("ACTIVE", "SUSPENDED")) {
            sql.update("DELETE FROM users");
            UUID id = superAdmin(status, unique("ac2"));
            String newEmail = unique("ac2-new");
            long version = version(id);

            List<Integer> exits = new ArrayList<>();
            new BootstrapRunner(bootstrap, newEmail, exits::add).run(null);

            assertThat(exits).as(status).containsExactly(0);
            assertThat(sql.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(1);
            assertThat(version(id)).isEqualTo(version);
            assertThat(sql.queryForObject("SELECT count(*) FROM vendor_invites", Integer.class)).isZero();
            assertThat(emailsTo(newEmail)).isEmpty();
        }
        assertThat(output.getAll()).contains("bootstrap.skipped").contains("ACTIVE").contains("SUSPENDED");
    }

    @Test
    void anInvitedSuperAdminWithAWorkingLink_isSkipped_noSecondEmail() throws Exception {
        String email = unique("twice");
        assertThat(bootstrap.run(email)).isEqualTo(Outcome.CREATED);

        assertThat(bootstrap.run(email)).isEqualTo(Outcome.SKIPPED);

        assertThat(emailsTo(email)).hasSize(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM vendor_invites", Integer.class)).isEqualTo(1);
    }

    // ── AC-3: an INVITED Super Admin whose link expired ────────────────────────────────────────────────

    @Test
    void ac3_anInvitedSuperAdminWhoseLinkExpired_getsANewLinkAndTheOldOneStaysDead() throws Exception {
        String email = unique("ac3");
        bootstrap.run(email);
        String oldToken = tokenIn(onlyEmailTo(email));
        sql.update("UPDATE vendor_invites SET expires_at = now() - interval '1 hour', version = version + 1");

        assertThat(bootstrap.run(email)).isEqualTo(Outcome.RESENT);

        assertThat(sql.queryForList("SELECT status FROM vendor_invites ORDER BY created_at", String.class))
                .containsExactly("EXPIRED", "SENT");
        List<JsonNode> sent = emailsTo(email);
        assertThat(sent).hasSize(2);
        String newToken = tokenIn(sent.get(1));
        assertThat(newToken).isNotEqualTo(oldToken);
        assertThat(error(() -> invites.inspect(oldToken)).code()).isEqualTo(ErrorCode.INVITE_EXPIRED);
        assertThat(invites.inspect(newToken).role()).isEqualTo(Role.SUPER_ADMIN);
        assertThat(invites.inspect(newToken).vendorName()).isNull();
    }

    @Test
    void anInvitedSuperAdminWithoutAnyLink_getsOne_atTheStoredEmailNotANewSetting() throws Exception {
        String stored = unique("stored");
        superAdmin("INVITED", stored);
        String setting = unique("setting");

        assertThat(bootstrap.run(setting)).isEqualTo(Outcome.RESENT);

        assertThat(emailsTo(stored)).hasSize(1);
        assertThat(emailsTo(setting)).isEmpty();   // the email is changed only in the database (FR-PF-06)
    }

    @Test
    void aRemovedSuperAdminLeavesRoomForANewOne() {
        superAdmin("REMOVED", unique("removed"));

        assertThat(bootstrap.run(unique("new"))).isEqualTo(Outcome.CREATED);

        assertThat(sql.queryForList("SELECT status FROM users WHERE role = 'SUPER_ADMIN' ORDER BY created_at",
                String.class)).containsExactly("REMOVED", "INVITED");
    }

    // ── AC-4: the link accepted, then one session at a time ───────────────────────────────────────────

    @Test
    void ac4_theLinkAccepted_theSuperAdminLogsIn_withOneSessionAtATime_andNoEventIsSent() throws Exception {
        String email = unique("ac4");
        bootstrap.run(email);

        AuthTokens first = invites.accept(tokenIn(onlyEmailTo(email)), PASSWORD, PASSWORD);
        AuthTokens second = logins.login(email, PASSWORD, false);

        assertThat(sql.queryForObject("SELECT status FROM users WHERE role = 'SUPER_ADMIN'", String.class))
                .isEqualTo("ACTIVE");
        assertThat(second.user().role()).isEqualTo(Role.SUPER_ADMIN);
        assertThat(error(() -> sessions.refresh(first.refreshToken(), true)).code())
                .isEqualTo(ErrorCode.SESSION_EXPIRED);   // the login ended the accept's session (FR-LI-07)
        assertThat(sessions.refresh(second.refreshToken(), true).refreshToken()).isNotBlank();
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Integer.class))
                .as("no account.reactivated: no service copies the Super Admin (D105)").isZero();
        assertThat(bootstrap.run(email)).isEqualTo(Outcome.SKIPPED);   // and the Job, run again, leaves it alone
    }

    // ── AC-5: two runs at once ──────────────────────────────────────────────────────────────────────────

    @Test
    void ac5_twoRunsAtOnce_oneSuperAdmin_oneLink_oneEmail() throws Exception {
        String email = unique("ac5");
        CountDownLatch start = new CountDownLatch(1);
        List<Outcome> outcomes = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<CompletableFuture<Outcome>> runs = List.of(
                    CompletableFuture.supplyAsync(() -> runAfter(start, email), pool),
                    CompletableFuture.supplyAsync(() -> runAfter(start, email), pool));
            start.countDown();
            for (CompletableFuture<Outcome> run : runs) {
                outcomes.add(run.get(30, TimeUnit.SECONDS));
            }
        }

        assertThat(outcomes).containsExactlyInAnyOrder(Outcome.CREATED, Outcome.SKIPPED);
        assertThat(sql.queryForObject("SELECT count(*) FROM users WHERE role = 'SUPER_ADMIN'", Integer.class))
                .isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM vendor_invites", Integer.class)).isEqualTo(1);
        assertThat(emailsTo(email)).hasSize(1);
    }

    @Test
    void theIndexItselfRefusesASecondSuperAdmin() {
        superAdmin("ACTIVE", unique("one"));

        assertThatThrownBy(() -> superAdmin("INVITED", unique("two")))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("users_one_super_admin_uk");
    }

    // ── SES down: the link expires, the Job fails, a later run sends a new one ────────────────────────

    @Test
    void sesDown_theLinkExpires_theRunnerExits1_andALaterRunSendsANewLink(CapturedOutput output) throws Exception {
        String email = unique("ses");
        List<Integer> exits = new ArrayList<>();
        pause(aws);
        try {
            new BootstrapRunner(bootstrap, email, exits::add).run(null);
        } finally {
            unpause(aws);
        }

        assertThat(exits).containsExactly(1);
        assertThat(sql.queryForObject("SELECT status FROM users WHERE role = 'SUPER_ADMIN'", String.class))
                .isEqualTo("INVITED");
        assertThat(sql.queryForObject("SELECT status FROM vendor_invites", String.class)).isEqualTo("EXPIRED");
        assertThat(output.getAll()).contains("bootstrap.email_failed");

        assertThat(bootstrap.run(email)).isEqualTo(Outcome.RESENT);
        // The paused LocalStack still delivers the timed-out tries once it runs again: only the newest link works.
        List<JsonNode> sent = emailsTo(email);
        assertThat(invites.inspect(tokenIn(sent.getLast())).role()).isEqualTo(Role.SUPER_ADMIN);
        for (JsonNode late : sent.subList(0, sent.size() - 1)) {
            assertThat(error(() -> invites.inspect(tokenIn(late))).code()).isEqualTo(ErrorCode.INVITE_EXPIRED);
        }
    }

    // ── A wrong set-up fails the Job with a clear reason, never the email ─────────────────────────────

    @Test
    void anEmailThatIsNoEmailFailsTheJob_andNothingIsWritten(CapturedOutput output) {
        for (String wrong : new String[] {"", "   ", "not-an-email", null}) {
            List<Integer> exits = new ArrayList<>();
            new BootstrapRunner(bootstrap, wrong, exits::add).run(null);
            assertThat(exits).as(String.valueOf(wrong)).containsExactly(1);
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
        assertThat(output.getAll()).contains("bootstrap.failed")
                .contains("sparta.account.bootstrap.admin-email (SPARTA_BOOTSTRAP_ADMIN_EMAIL) must be a valid email")
                .doesNotContain("not-an-email");
    }

    @Test
    void anEmailThatIsACustomersFailsTheJob_withoutNamingIt(CapturedOutput output) {
        String email = unique("taken");
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, 'mia_lee', 'Mia', 'Lee')", Ids.newId(), email);

        assertThatThrownBy(() -> bootstrap.run(email.toUpperCase())).isInstanceOf(Refused.class)
                .hasMessage("the bootstrap email is already another account's: set another "
                        + "SPARTA_BOOTSTRAP_ADMIN_EMAIL");
        List<Integer> exits = new ArrayList<>();
        new BootstrapRunner(bootstrap, email, exits::add).run(null);

        assertThat(exits).containsExactly(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM users WHERE role = 'SUPER_ADMIN'", Integer.class))
                .isZero();
        assertThat(output.getAll()).contains("bootstrap.failed").doesNotContain(email);
    }

    @Test
    void theLogsNameTheUserButNeverTheEmailTheTokenOrTheLink(CapturedOutput output) throws Exception {
        String email = unique("logs");
        bootstrap.run(email);
        UUID id = sql.queryForObject("SELECT id FROM users WHERE role = 'SUPER_ADMIN'", UUID.class);
        String token = tokenIn(onlyEmailTo(email));
        sql.update("UPDATE vendor_invites SET expires_at = now() - interval '1 hour', version = version + 1");
        bootstrap.run(email);
        bootstrap.run(email);

        assertThat(output.getAll()).contains("bootstrap.created").contains("bootstrap.resent")
                .contains("bootstrap.skipped").contains(id.toString())
                .doesNotContain(email).doesNotContain(token).doesNotContain(LINK);
    }

    // ── The Job's profile ──────────────────────────────────────────────────────────────────────────

    @Test
    void theBootstrapProfileServesNothing_sendsNoEvent_andReadsTheSpecsVariable() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application-bootstrap.yml"));
        var profile = yaml.getObject();

        assertThat(profile).containsEntry("spring.main.web-application-type", "none")
                .containsEntry("spring.grpc.server.enabled", false)
                .containsEntry("sparta.outbox.enabled", false)
                .containsEntry("sparta.account.bootstrap.admin-email", "${SPARTA_BOOTSTRAP_ADMIN_EMAIL:}");
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private Outcome runAfter(CountDownLatch start, String email) {
        try {
            start.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return bootstrap.run(email);
    }

    private UUID superAdmin(String status, String email) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email) VALUES (?, 'SUPER_ADMIN', ?, ?)", id, status, email);
        return id;
    }

    private long version(UUID id) {
        return sql.queryForObject("SELECT version FROM users WHERE id = ?", Long.class, id);
    }

    private static SpartaException error(Runnable call) {
        SpartaException e = catchThrowableOfType(SpartaException.class, call::run);
        assertThat(e).as("the call should fail").isNotNull();
        return e;
    }

    private static JsonNode onlyEmailTo(String to) throws Exception {
        List<JsonNode> sent = emailsTo(to);
        assertThat(sent).hasSize(1);
        return sent.get(0);
    }

    private static String text(JsonNode email) {
        return email.path("Body").path("text_part").asText();
    }

    /** The token in an invite email's link. */
    private static String tokenIn(JsonNode email) {
        String text = text(email);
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
