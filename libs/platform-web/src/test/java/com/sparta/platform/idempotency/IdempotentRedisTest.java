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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.sparta.platform.conventions.Idempotent;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * @Idempotent(store = REDIS) in a service that has Redis and no database (CON-04 AC-1 to AC-5 with the Redis store):
 * a start sign-up like ACC-03, which keeps its pending sign-up in Redis and "sends" one email per run.
 */
@SpringBootTest(classes = IdempotentRedisTest.App.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.application.name=web", "spring.grpc.server.port=0", "management.server.port=0",
                // A service with Redis and no database (JDBC is on the test classpath for other tests).
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"})
@Testcontainers
class IdempotentRedisTest {

    static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void redis(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    /** Nested classes of a test class are not found by the component scan: the controller is imported. */
    @SpringBootApplication
    @Import({SignUps.class, Calls.class})
    static class App {
    }

    public static class Calls {
        final AtomicInteger emails = new AtomicInteger();
        final AtomicBoolean failAfterEmail = new AtomicBoolean();
        volatile CountDownLatch hold = new CountDownLatch(0);
    }

    public record StartSignup(@NotBlank String email) {
    }

    public record Started(String signupId, String maskedEmail) {
    }

    @RestController
    @RequestMapping("/t")
    public static class SignUps {

        final StringRedisTemplate redis;
        final Calls calls;

        public SignUps(StringRedisTemplate redis, Calls calls) {
            this.redis = redis;
            this.calls = calls;
        }

        @PostMapping("/signups")
        @ResponseStatus(HttpStatus.ACCEPTED)
        @Idempotent(scope = "test.startSignup", store = Idempotent.Store.REDIS)
        public Started start(@Valid @RequestBody StartSignup body) throws InterruptedException {
            if (Boolean.TRUE.equals(redis.opsForSet().isMember("test:registered", body.email()))) {
                throw new SpartaException(ErrorCode.EMAIL_ALREADY_REGISTERED, "email");
            }
            String id = UUID.randomUUID().toString();
            redis.opsForValue().set("test:signup:" + id, body.email());
            calls.emails.incrementAndGet();
            if (calls.failAfterEmail.getAndSet(false)) {
                throw new IllegalStateException("the mail service broke");
            }
            if (!calls.hold.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("held too long");
            }
            return new Started(id, body.email().charAt(0) + "***");
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    Calls calls;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    JsonMapper json;

    final HttpClient http = HttpClient.newHttpClient();

    record Reply(int status, String body) {
    }

    @BeforeEach
    void empty() {
        redis.getConnectionFactory().getConnection().serverCommands().flushAll();
        calls.emails.set(0);
        calls.failAfterEmail.set(false);
        calls.hold = new CountDownLatch(0);
    }

    Reply start(String key, String email) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/t/signups"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"email\": \"" + email + "\"}"));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    String code(Reply reply) {
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) json.readValue(reply.body(), MAP).get("error");
        return (String) error.get("code");
    }

    @Test
    void theSameKeyTwiceGivesTheSame202AndOneEmail() {   // AC-1, ACC-03 AC-7
        String key = UUID.randomUUID().toString();

        Reply first = start(key, "ann@example.com");
        Reply second = start(key, "ann@example.com");

        assertThat(first.status()).isEqualTo(202);
        assertThat(second.status()).isEqualTo(202);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(calls.emails).hasValue(1);
    }

    @Test
    void theSameKeyWithAnotherEmailIsKeyReused() {   // AC-2
        String key = UUID.randomUUID().toString();
        start(key, "ann@example.com");

        Reply other = start(key, "bob@example.com");

        assertThat(other.status()).isEqualTo(409);
        assertThat(code(other)).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(calls.emails).hasValue(1);
    }

    @Test
    void aSecondCallWhileTheFirstRunsIsInProgressAtOnce() throws Exception {   // AC-3
        String key = UUID.randomUUID().toString();
        calls.hold = new CountDownLatch(1);
        CompletableFuture<Reply> first = CompletableFuture.supplyAsync(() -> start(key, "ann@example.com"));
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (calls.emails.get() == 0 && System.nanoTime() < end) {
            Thread.sleep(20);
        }

        Reply second = start(key, "ann@example.com");
        calls.hold.countDown();

        assertThat(second.status()).isEqualTo(409);
        assertThat(code(second)).isEqualTo("REQUEST_IN_PROGRESS");
        assertThat(first.get(10, TimeUnit.SECONDS).status()).isEqualTo(202);
        assertThat(start(key, "ann@example.com").body()).isEqualTo(first.get().body());   // stored once it's done
        assertThat(calls.emails).hasValue(1);
    }

    @Test
    void aBusinessErrorIsReplayedWithoutRunningAgain() {   // AC-4
        redis.opsForSet().add("test:registered", "ann@example.com");
        String key = UUID.randomUUID().toString();
        assertThat(code(start(key, "ann@example.com"))).isEqualTo("EMAIL_ALREADY_REGISTERED");

        redis.delete("test:registered");
        Reply retry = start(key, "ann@example.com");

        assertThat(retry.status()).isEqualTo(409);
        assertThat(code(retry)).isEqualTo("EMAIL_ALREADY_REGISTERED");
        assertThat(calls.emails).hasValue(0);
    }

    @Test
    void anUnexpectedErrorFreesTheKeySoTheRetryRunsAgain() {   // AC-5
        String key = UUID.randomUUID().toString();
        calls.failAfterEmail.set(true);
        assertThat(start(key, "ann@example.com").status()).isEqualTo(500);

        Reply retry = start(key, "ann@example.com");

        assertThat(retry.status()).isEqualTo(202);
        assertThat(calls.emails).hasValue(2);   // Redis has no rollback: the work of the failed call stays done
    }

    @Test
    void theRecordIsInRedisUnderTheSpecsKey() {
        String key = UUID.randomUUID().toString();
        start(key, "ann@example.com");

        assertThat(redis.keys("idem:test.startSignup:ip:*:" + key)).hasSize(1);
    }
}
