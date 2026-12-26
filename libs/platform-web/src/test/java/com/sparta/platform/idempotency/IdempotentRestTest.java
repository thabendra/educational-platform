package com.sparta.platform.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.conventions.Idempotent;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * @Idempotent on REST handlers of a running service (CON-04 AC-1 to AC-5): real HTTP, PostgreSQL migrated by Flyway
 * like a service (db/common, db/jobs, db/web, then this test's db/migration), and platform-jobs for the purge.
 */
@SpringBootTest(classes = IdempotentRestTest.App.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.application.name=web", "spring.flyway.enabled=true", "spring.grpc.server.port=0",
                "management.server.port=0"})
@Testcontainers
class IdempotentRestTest {

    static final String KEY = "Idempotency-Key";
    static final String USER = "0193ab00-0000-7000-8000-000000000042";
    static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("web").withUsername("web").withPassword("test-only-password");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DB::getJdbcUrl);
        registry.add("spring.datasource.username", DB::getUsername);
        registry.add("spring.datasource.password", DB::getPassword);
    }

    /** Nested classes of a test class are not found by the component scan: the controller is imported. */
    @SpringBootApplication
    @Import({Accounts.class, Calls.class})
    static class App {
    }

    public record NewAccount(@NotBlank String name, String team) {
    }

    public record Account(UUID id, String name, String team) {
    }

    /** What the handlers did, outside the controller (which is a proxy, because of @Idempotent). */
    public static class Calls {
        final AtomicInteger runs = new AtomicInteger();
        final AtomicBoolean failAfterInsert = new AtomicBoolean();
        volatile CountDownLatch hold = new CountDownLatch(0);
    }

    /** A test create operation: one row per call, USERNAME_TAKEN for a name that exists. */
    @RestController
    @RequestMapping("/t")
    public static class Accounts {

        final JdbcTemplate jdbc;
        final Calls calls;

        public Accounts(JdbcTemplate jdbc, Calls calls) {
            this.jdbc = jdbc;
            this.calls = calls;
        }

        @PostMapping("/accounts")
        @ResponseStatus(HttpStatus.CREATED)
        @Idempotent(scope = "test.createAccount")
        public Account create(@Valid @RequestBody NewAccount body) throws InterruptedException {
            calls.runs.incrementAndGet();
            if (jdbc.queryForObject("SELECT count(*) FROM test_account WHERE name = ?", Long.class, body.name()) > 0) {
                throw new SpartaException(ErrorCode.USERNAME_TAKEN, "name");
            }
            var account = new Account(UUID.randomUUID(), body.name(), body.team() == null ? "" : body.team());
            jdbc.update("INSERT INTO test_account (id, name, team) VALUES (?, ?, ?)", account.id(), account.name(),
                    account.team());
            if (calls.failAfterInsert.getAndSet(false)) {
                throw new IllegalStateException("the disk is full");   // an unexpected error, after the insert
            }
            if (!calls.hold.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("held too long");
            }
            return account;
        }

        @PostMapping("/teams/{team}/accounts")
        @ResponseStatus(HttpStatus.CREATED)
        @Idempotent(scope = "test.joinTeam")
        public Account join(@PathVariable String team, @Valid @RequestBody NewAccount body)
                throws InterruptedException {
            return create(new NewAccount(body.name(), team));
        }

        @PostMapping("/notes")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @Idempotent(scope = "test.note", required = false)
        public void note(@RequestBody NewAccount body) {
            calls.runs.incrementAndGet();
        }

        @PostMapping("/busy")
        @Idempotent(scope = "test.busy")
        public Account busy(@RequestBody NewAccount body) {
            calls.runs.incrementAndGet();
            throw new SpartaException(ErrorCode.SERVICE_UNAVAILABLE);   // retry LATER: worth trying again
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    Calls accounts;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @Autowired
    MeterRegistry meters;

    final HttpClient http = HttpClient.newHttpClient();

    record Reply(int status, String body) {
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE test_account, idempotency_record");
        accounts.runs.set(0);
        accounts.failAfterInsert.set(false);
        accounts.hold = new CountDownLatch(0);
    }

    Reply post(String path, String key, String body, String... headers) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header(KEY, key);
        }
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    Map<String, Object> error(Reply reply) {
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) json.readValue(reply.body(), MAP).get("error");
        return error;
    }

    long rows() {
        return jdbc.queryForObject("SELECT count(*) FROM test_account", Long.class);
    }

    @Test
    void theSameKeyAndBodyTwiceCreateOneRowAndGiveTheSameReply() {   // AC-1
        String key = UUID.randomUUID().toString();
        var replayed = meters.counter("idempotency.replays", "scope", "test.createAccount", "result", "replayed");
        double before = replayed.count();

        Reply first = post("/t/accounts", key, "{\"name\": \"ann\"}");
        Reply second = post("/t/accounts", key, "{\"name\": \"ann\"}");

        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(201);
        assertThat(json.readTree(second.body())).isEqualTo(json.readTree(first.body()));
        assertThat(rows()).isEqualTo(1);
        assertThat(accounts.runs).hasValue(1);
        assertThat(replayed.count() - before).isEqualTo(1);
    }

    @Test
    void theSameRequestWrittenDifferentlyIsTheSameRequest() {
        String key = UUID.randomUUID().toString();
        Reply first = post("/t/accounts", key, "{\"name\": \"ann\", \"team\": \"red\"}");

        // Other key order, other spaces, and spaces the text rules trim: the same details.
        Reply second = post("/t/accounts", key, "{ \"team\":\"red\",\"name\":\"  ann  \" }");

        assertThat(second.status()).isEqualTo(201);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(accounts.runs).hasValue(1);
    }

    @Test
    void theSameKeyWithAnotherBodyIsKeyReusedAndChangesNothing() {   // AC-2
        String key = UUID.randomUUID().toString();
        post("/t/accounts", key, "{\"name\": \"ann\"}");

        Reply other = post("/t/accounts", key, "{\"name\": \"bob\"}");

        assertThat(other.status()).isEqualTo(409);
        assertThat(error(other)).containsEntry("code", "IDEMPOTENCY_KEY_REUSED");
        assertThat(rows()).isEqualTo(1);
        assertThat(accounts.runs).hasValue(1);
    }

    @Test
    void theSameKeyOnAnotherPathIsOtherDetails() {
        String key = UUID.randomUUID().toString();
        assertThat(post("/t/teams/red/accounts", key, "{\"name\": \"ann\"}").status()).isEqualTo(201);

        Reply other = post("/t/teams/blue/accounts", key, "{\"name\": \"ann\"}");

        assertThat(other.status()).isEqualTo(409);
        assertThat(error(other)).containsEntry("code", "IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void twoCallsAtOnceDoTheWorkOnce() throws Exception {   // AC-3
        String key = UUID.randomUUID().toString();
        accounts.hold = new CountDownLatch(1);

        CompletableFuture<Reply> first = CompletableFuture.supplyAsync(() -> post("/t/accounts", key,
                "{\"name\": \"ann\"}"));
        waitUntil(() -> accounts.runs.get() == 1);
        CompletableFuture<Reply> second = CompletableFuture.supplyAsync(() -> post("/t/accounts", key,
                "{\"name\": \"ann\"}"));
        Thread.sleep(300);
        assertThat(second).isNotDone();   // waiting for the first one's record
        accounts.hold.countDown();

        Reply a = first.get(10, TimeUnit.SECONDS);
        Reply b = second.get(10, TimeUnit.SECONDS);
        assertThat(a.status()).isEqualTo(201);
        assertThat(b.status()).isEqualTo(201);
        assertThat(b.body()).isEqualTo(a.body());
        assertThat(rows()).isEqualTo(1);
        assertThat(accounts.runs).hasValue(1);
    }

    @Test
    void aBusinessErrorIsReplayedWithoutRunningAgain() {   // AC-4
        post("/t/accounts", UUID.randomUUID().toString(), "{\"name\": \"ann\"}");
        String key = UUID.randomUUID().toString();
        Reply taken = post("/t/accounts", key, "{\"name\": \"ann\"}");
        assertThat(taken.status()).isEqualTo(409);
        assertThat(error(taken)).containsEntry("code", "USERNAME_TAKEN").containsEntry("field", "name");
        int runs = accounts.runs.get();

        jdbc.update("DELETE FROM test_account");   // the name is free now, but the retry must not run again
        Reply retry = post("/t/accounts", key, "{\"name\": \"ann\"}");

        assertThat(retry.status()).isEqualTo(409);
        assertThat(error(retry)).containsEntry("code", "USERNAME_TAKEN").containsEntry("field", "name");
        assertThat(accounts.runs).hasValue(runs);
        assertThat(rows()).isZero();
    }

    @Test
    void anUnexpectedErrorLeavesNoRecordSoTheRetryRunsAgain() {   // AC-5
        String key = UUID.randomUUID().toString();
        accounts.failAfterInsert.set(true);

        Reply failed = post("/t/accounts", key, "{\"name\": \"ann\"}");
        assertThat(failed.status()).isEqualTo(500);
        assertThat(rows()).isZero();   // the insert rolled back with it

        Reply retry = post("/t/accounts", key, "{\"name\": \"ann\"}");

        assertThat(retry.status()).isEqualTo(201);
        assertThat(accounts.runs).hasValue(2);
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void anErrorWorthRetryingIsNotStored() {
        String key = UUID.randomUUID().toString();

        assertThat(post("/t/busy", key, "{\"name\": \"ann\"}").status()).isEqualTo(503);
        assertThat(post("/t/busy", key, "{\"name\": \"ann\"}").status()).isEqualTo(503);

        assertThat(accounts.runs).hasValue(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_record", Long.class)).isZero();
    }

    @Test
    void aMissingKeyWhereRequiredIsFieldInvalid() {
        Reply missing = post("/t/accounts", null, "{\"name\": \"ann\"}");

        assertThat(missing.status()).isEqualTo(400);
        assertThat(error(missing)).containsEntry("code", "FIELD_INVALID").containsEntry("field", KEY);
        assertThat(accounts.runs).hasValue(0);
    }

    @Test
    void aKeyThatIsNotAUuidIsFieldInvalid() {
        Reply bad = post("/t/accounts", "not-a-uuid", "{\"name\": \"ann\"}");

        assertThat(bad.status()).isEqualTo(400);
        assertThat(error(bad)).containsEntry("code", "FIELD_INVALID").containsEntry("field", KEY);
    }

    @Test
    void anOptionalKeyMayBeLeftOutAndThenEveryCallRuns() {
        assertThat(post("/t/notes", null, "{\"name\": \"a\"}").status()).isEqualTo(204);
        assertThat(post("/t/notes", null, "{\"name\": \"a\"}").status()).isEqualTo(204);
        assertThat(accounts.runs).hasValue(2);

        String key = UUID.randomUUID().toString();
        assertThat(post("/t/notes", key, "{\"name\": \"a\"}").status()).isEqualTo(204);
        Reply again = post("/t/notes", key, "{\"name\": \"a\"}");
        assertThat(again.status()).isEqualTo(204);
        assertThat(again.body()).isEmpty();
        assertThat(accounts.runs).hasValue(3);
    }

    @Test
    void theKeyBelongsToTheCaller() {
        String key = UUID.randomUUID().toString();

        assertThat(post("/t/accounts", key, "{\"name\": \"ann\"}", "X-User-Id", USER).status()).isEqualTo(201);
        Reply otherUser = post("/t/accounts", key, "{\"name\": \"bob\"}", "X-User-Id",
                "0193ab00-0000-7000-8000-000000000043");
        Reply publicCaller = post("/t/accounts", key, "{\"name\": \"cy\"}", "X-Forwarded-For", "203.0.113.9");

        assertThat(otherUser.status()).isEqualTo(201);
        assertThat(publicCaller.status()).isEqualTo(201);
        assertThat(rows()).isEqualTo(3);
        assertThat(jdbc.queryForList("SELECT owner FROM idempotency_record", String.class))
                .contains(USER).anySatisfy(owner -> assertThat(owner).matches("ip:[0-9a-f]{32}"))
                .noneSatisfy(owner -> assertThat(owner).contains("203.0.113.9"));
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out");
            }
            Thread.sleep(20);
        }
    }
}
