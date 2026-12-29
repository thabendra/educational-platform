package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.sparta.platform.core.id.Ids;

/** resend_code and undo_resend on a real Redis (ACC-05): a sign-up started with send_code, then resent. */
@Testcontainers
class ResendStoreTest {

    @Container
    static GenericContainer<?> container = TestRedis.create();

    static final Instant NOW = Instant.parse("2026-12-28T10:00:00Z");
    static final String COOLDOWN = "code_cooldown:{mia@example.test}";
    static final String COUNT = "code_count:{mia@example.test}";
    static final String HOLD = "username:{mia_k}";

    static StringRedisTemplate redis;
    SignupStore store;
    PendingSignup mia;
    String key;

    @BeforeAll
    static void connect() {
        redis = TestRedis.template(container);
    }

    @AfterAll
    static void disconnect() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    /** Mia started sign-up 70 s ago: her first code is out, the cooldown over, the username held. */
    @BeforeEach
    void miaStartedSignup() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        store = storeWith(TestSignupSettings.defaults());
        mia = new PendingSignup(Ids.newId(), "Mia", "Kim", "Mia_K", "Mia@Example.test", "$argon2id$fake");
        assertThat(store.holdUsername(mia.username(), mia.email(), mia.signupId())).isTrue();
        assertThat(store.sendCode(mia, "old-hash")).isEqualTo(new SendResult.Sent(1));
        redis.delete(COOLDOWN);
        redis.expire(HOLD, Duration.ofSeconds(530));
        redis.opsForHash().put(key = SignupStore.signupKey(mia.signupId()), "tries", "3");
        redis.expire(key, Duration.ofHours(20));   // started some hours ago
    }

    // ── pending ───────────────────────────────────────────────────────────────

    @Test
    void pendingGivesTheUsernameAndEmailOrNothing() {
        assertThat(store.pending(mia.signupId()))
                .contains(new SignupStore.Pending("Mia_K", "Mia@Example.test", false));
        assertThat(store.pending(UUID.randomUUID())).isEmpty();

        redis.opsForHash().put(key, "replacedBy", Ids.newId().toString());
        assertThat(store.pending(mia.signupId())).hasValueSatisfying(p -> assertThat(p.replaced()).isTrue());
    }

    // ── resend_code ───────────────────────────────────────────────────────────

    @Test
    void ac1_theNewCodeReplacesTheOldOneWithTenMinutesAndFiveTriesAndTheHoldIsRenewed() {
        assertThat(resend("new-hash")).isEqualTo(new ResendResult.Sent(1));

        Map<Object, Object> hash = redis.opsForHash().entries(key);
        assertThat(hash).containsEntry("codeHash", "new-hash").containsEntry("tries", "0")
                .containsEntry("resends", "1")
                .containsEntry("codeExpiresAt", String.valueOf(NOW.plusSeconds(600).toEpochMilli()))
                .containsEntry("passwordHash", "$argon2id$fake").containsEntry("username", "Mia_K");
        assertThat(ttl(key)).isBetween(71_990L, 72_000L);   // the 24 h from the start, unchanged
        assertThat(redis.opsForValue().get(HOLD)).isEqualTo(mia.signupId().toString());
        assertThat(ttl(HOLD)).isBetween(590L, 600L);
        assertThat(ttl(COOLDOWN)).isBetween(50L, 60L);
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("2");
    }

    @Test
    void ac2_withinTheCooldownItWaitsTheTimeLeftAndNothingChanges() {
        redis.opsForValue().set(COOLDOWN, "1", Duration.ofSeconds(40));   // a code 20 s ago

        ResendResult result = resend("new-hash");

        assertThat(result).isInstanceOf(ResendResult.TooSoon.class);
        assertThat(((ResendResult.TooSoon) result).retryAfterSec()).isBetween(38, 40);
        unchanged();
    }

    @Test
    void ac3_fiveCodesThisHourIsTheLimitAndNothingChanges() {
        redis.opsForValue().set(COUNT, "5", Duration.ofMinutes(25));   // sign-up and reset codes together

        ResendResult result = resend("new-hash");

        assertThat(result).isInstanceOf(ResendResult.Limit.class);
        assertThat(((ResendResult.Limit) result).retryAfterSec()).isBetween(1490, 1500);
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("5");
        assertThat(redis.opsForHash().get(key, "codeHash")).isEqualTo("old-hash");
    }

    @Test
    void ac4_aUsernameHeldByAnotherSignupIsTakenAndNothingChanges() {
        redis.opsForValue().set(HOLD, Ids.newId().toString(), Duration.ofMinutes(10));   // Mia's hold ran out

        assertThat(resend("new-hash")).isEqualTo(new ResendResult.UsernameTaken());
        assertThat(redis.opsForHash().get(key, "codeHash")).isEqualTo("old-hash");
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("1");
        assertThat(redis.hasKey(COOLDOWN)).isFalse();
    }

    @Test
    void aHoldThatRanOutAndIsFreeIsTakenAgain() {
        redis.delete(HOLD);

        assertThat(resend("new-hash")).isEqualTo(new ResendResult.Sent(1));
        assertThat(redis.opsForValue().get(HOLD)).isEqualTo(mia.signupId().toString());
        assertThat(ttl(HOLD)).isBetween(590L, 600L);
    }

    @Test
    void ac6_afterFiveResendsTheSixthIsRefused() {
        for (int i = 1; i <= 5; i++) {
            redis.delete(List.of(COOLDOWN, COUNT));   // only the per sign-up count matters here
            assertThat(resend("hash-" + i)).isEqualTo(new ResendResult.Sent(i));
        }
        redis.delete(List.of(COOLDOWN, COUNT));

        assertThat(resend("hash-6")).isEqualTo(new ResendResult.ResendsUsed());
        assertThat(redis.opsForHash().get(key, "codeHash")).isEqualTo("hash-5");
    }

    @Test
    void theLimitsAreTheSettings() {
        store = storeWith(TestSignupSettings.withCode(new AccountSignupProperties.Code(6, 300, 10, 5, 1, 5)));

        assertThat(resend("hash-1")).isEqualTo(new ResendResult.Sent(1));
        assertThat(ttl(COOLDOWN)).isBetween(1L, 10L);
        assertThat(redis.opsForHash().get(key, "codeExpiresAt"))
                .isEqualTo(String.valueOf(NOW.plusSeconds(300).toEpochMilli()));
        redis.delete(COOLDOWN);
        assertThat(resend("hash-2")).isEqualTo(new ResendResult.ResendsUsed());
    }

    @Test
    void aMissingSignupIsNotFoundAndNoKeyIsMade() {
        redis.delete(key);

        assertThat(resend("new-hash")).isEqualTo(new ResendResult.NotFound());
        assertThat(redis.hasKey(key)).isFalse();
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("1");
    }

    @Test
    void aSignupReplacedByANewerOneIsReplaced() {
        PendingSignup newer = new PendingSignup(Ids.newId(), "Mia", "Kim", "mia_k2", "mia@example.test", "$x");
        assertThat(store.sendCode(newer, "newer-hash")).isEqualTo(new SendResult.Sent(2));
        redis.delete(COOLDOWN);

        assertThat(resend("new-hash")).isEqualTo(new ResendResult.Replaced());
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("2");
    }

    @Test
    void twoResendsAtOnceLetOnlyOnePass() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResendResult>> both = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            for (String hash : List.of("a-hash", "b-hash")) {
                both.add(threads.submit(() -> {
                    go.await();
                    return resend(hash);
                }));
            }
            go.countDown();
            List<ResendResult> results = new ArrayList<>();
            for (Future<ResendResult> result : both) {
                results.add(result.get());
            }
            assertThat(results).containsOnlyOnce(new ResendResult.Sent(1));
            assertThat(results).filteredOn(ResendResult.TooSoon.class::isInstance).hasSize(1);
        }
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("2");
    }

    // ── undo_resend ───────────────────────────────────────────────────────────

    @Test
    void ac5_undoGivesTheCooldownAndTheCountsBackAndTheOldCodeStaysGone() {
        resend("new-hash");

        store.undoResend(mia.signupId(), "MIA@example.test");

        Map<Object, Object> hash = redis.opsForHash().entries(key);
        assertThat(hash).containsEntry("resends", "0").doesNotContainKey("codeHash")
                .doesNotContainKey("codeExpiresAt").containsEntry("username", "Mia_K");
        assertThat(ttl(key)).isBetween(71_990L, 72_000L);
        assertThat(redis.hasKey(COOLDOWN)).isFalse();
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("1");
        assertThat(resend("again-hash")).isEqualTo(new ResendResult.Sent(1));   // the visitor asks again
    }

    @Test
    void undoOfTheHoursOnlyCodeRemovesTheCount() {
        redis.delete(COUNT);
        resend("new-hash");

        store.undoResend(mia.signupId(), mia.email());

        assertThat(redis.hasKey(COUNT)).isFalse();
    }

    @Test
    void undoOfASignupThatEndedMakesNoKey() {
        resend("new-hash");
        redis.delete(key);

        store.undoResend(mia.signupId(), mia.email());

        assertThat(redis.hasKey(key)).isFalse();
        assertThat(redis.hasKey(COOLDOWN)).isFalse();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    ResendResult resend(String codeHash) {
        return store.resendCode(mia.signupId(), new SignupStore.Pending("Mia_K", "Mia@Example.test", false), codeHash);
    }

    void unchanged() {
        assertThat(redis.opsForHash().entries(key)).containsEntry("codeHash", "old-hash").containsEntry("tries", "3")
                .containsEntry("resends", "0");
        assertThat(ttl(HOLD)).isBetween(520L, 530L);
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("1");
    }

    static SignupStore storeWith(AccountSignupProperties settings) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(NOW, ZoneOffset.UTC));
        return new SignupStore(redis, settings, beans.getBeanProvider(Clock.class));
    }

    static long ttl(String key) {
        Long seconds = redis.getExpire(key);
        return seconds == null ? -3 : seconds;
    }
}
