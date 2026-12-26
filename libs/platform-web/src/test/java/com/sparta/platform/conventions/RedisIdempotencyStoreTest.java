package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.sparta.platform.conventions.IdempotencyStore.StoredReply;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import tools.jackson.databind.json.JsonMapper;

/** The Redis idempotency store on a real Redis (CON-04): idem:{scope}:{owner}:{key}, 60 s while running, 24 h done. */
@Testcontainers
class RedisIdempotencyStoreTest {

    static final String HASH_A = "a".repeat(64);
    static final String HASH_B = "b".repeat(64);
    static final JsonMapper JSON = JsonMapper.builder().build();

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static LettuceConnectionFactory connections;
    static StringRedisTemplate redis;
    static RedisIdempotencyStore store;

    @BeforeAll
    static void connect() {
        connections = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connections.afterPropertiesSet();
        connections.start();
        redis = new StringRedisTemplate(connections);
        store = new RedisIdempotencyStore(redis, JSON, Duration.ofHours(24));
    }

    @AfterAll
    static void close() {
        connections.destroy();
    }

    @BeforeEach
    void empty() {
        redis.getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    static IdempotencyRecord record(UUID key, String hash) {
        return new IdempotencyRecord("account.startSignup", "ip:0123abcd", key, hash);
    }

    static void assertError(Runnable call, ErrorCode code) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(SpartaException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    @Test
    void theKeyHasTheSpecsName() {
        UUID key = UUID.randomUUID();
        store.claim(record(key, HASH_A));

        assertThat(redis.hasKey("idem:account.startSignup:ip:0123abcd:" + key)).isTrue();
    }

    @Test
    void aClaimLivesSixtySecondsAndTheReply24Hours() {
        UUID key = UUID.randomUUID();
        String name = RedisIdempotencyStore.key(record(key, HASH_A));

        store.claim(record(key, HASH_A));
        assertThat(redis.getExpire(name)).isBetween(55L, 60L);

        store.complete(record(key, HASH_A), 202, "{\"signupId\": \"s1\"}");
        assertThat(redis.getExpire(name)).isBetween(Duration.ofHours(24).toSeconds() - 5, Duration.ofHours(24).toSeconds());
    }

    @Test
    void theStoredValueHasTheSpecsFields() {
        UUID key = UUID.randomUUID();
        store.claim(record(key, HASH_A));
        store.complete(record(key, HASH_A), 202, "{\"signupId\":\"s1\"}");

        var value = JSON.readTree(redis.opsForValue().get(RedisIdempotencyStore.key(record(key, HASH_A))));

        assertThat(value.path("requestHash").asString()).isEqualTo(HASH_A);
        assertThat(value.path("status").asString()).isEqualTo("DONE");
        assertThat(value.path("replyStatus").asInt()).isEqualTo(202);
        assertThat(value.path("replyBody").asString()).isEqualTo("{\"signupId\":\"s1\"}");
    }

    @Test
    void theFirstClaimRunsAndTheSameRequestAgainGetsTheReply() {
        UUID key = UUID.randomUUID();
        assertThat(store.claim(record(key, HASH_A))).isEmpty();
        store.complete(record(key, HASH_A), 202, "{\"signupId\":\"s1\"}");

        Optional<StoredReply> again = store.claim(record(key, HASH_A));

        assertThat(again).hasValue(new StoredReply(202, "{\"signupId\":\"s1\"}"));
    }

    @Test
    void otherDetailsAreKeyReusedAndARunningRequestIsInProgressAtOnce() {
        UUID key = UUID.randomUUID();
        store.claim(record(key, HASH_A));

        assertError(() -> store.claim(record(key, HASH_A)), ErrorCode.REQUEST_IN_PROGRESS);
        assertError(() -> store.claim(record(key, HASH_B)), ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void forgettingFreesTheKeySoTheRetryRunsAgain() {
        UUID key = UUID.randomUUID();
        store.claim(record(key, HASH_A));

        store.forget(record(key, HASH_A));

        assertThat(store.claim(record(key, HASH_A))).isEmpty();
    }

    @Test
    void forgetNeverRemovesAStoredReply() {
        UUID key = UUID.randomUUID();
        store.claim(record(key, HASH_A));
        store.complete(record(key, HASH_A), 202, null);

        store.forget(record(key, HASH_A));

        assertThat(store.claim(record(key, HASH_A))).hasValue(new StoredReply(202, null));
    }

    @Test
    void completingAfterTheClaimExpiredIsRefusedAndTouchesNothing() {
        UUID key = UUID.randomUUID();
        store.claim(record(key, HASH_A));
        redis.delete(RedisIdempotencyStore.key(record(key, HASH_A)));   // as if the 60 s had passed

        assertThatThrownBy(() -> store.complete(record(key, HASH_A), 202, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(redis.hasKey(RedisIdempotencyStore.key(record(key, HASH_A)))).isFalse();
    }

    @Test
    void aReplyOver16KbIsRefused() {
        UUID key = UUID.randomUUID();
        store.claim(record(key, HASH_A));

        assertThatThrownBy(() -> store.complete(record(key, HASH_A), 202,
                "\"" + "y".repeat(IdempotencyStore.MAX_REPLY_BYTES) + "\"")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theRetentionMustOutliveTheClaim() {
        assertThatThrownBy(() -> new RedisIdempotencyStore(redis, JSON, Duration.ofSeconds(30)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
