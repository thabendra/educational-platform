package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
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

/** The Lua scripts of ACC-03 on a real Redis: every branch of send_code, undo_send and the username hold. */
@Testcontainers
class SignupStoreTest {

    @Container
    static GenericContainer<?> container = TestRedis.create();

    static final Instant NOW = Instant.parse("2026-12-28T10:00:00Z");

    static StringRedisTemplate redis;
    SignupStore store;

    @BeforeAll
    static void connect() {
        redis = TestRedis.template(container);
    }

    @AfterAll
    static void disconnect() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        store = storeWith(TestSignupSettings.defaults());
    }

    // ── send_code ─────────────────────────────────────────────────────────────

    @Test
    void aFirstSendStoresTheSignupForADay() {
        PendingSignup mia = pending("Mia@Example.test", "Mia_K");

        assertThat(store.sendCode(mia, "hash-1")).isEqualTo(new SendResult.Sent(1));

        Map<Object, Object> hash = redis.opsForHash().entries(SignupStore.signupKey(mia.signupId()));
        assertThat(hash).containsEntry("firstName", "Mia").containsEntry("lastName", "Kim")
                .containsEntry("username", "Mia_K").containsEntry("email", "Mia@Example.test")   // as typed
                .containsEntry("passwordHash", "$argon2id$fake").containsEntry("codeHash", "hash-1")
                .containsEntry("codeExpiresAt", String.valueOf(NOW.plusSeconds(600).toEpochMilli()))
                .containsEntry("tries", "0").containsEntry("resends", "0")
                .containsEntry("createdAt", String.valueOf(NOW.toEpochMilli())).doesNotContainKey("replacedBy");
        assertThat(ttl(SignupStore.signupKey(mia.signupId()))).isBetween(86_390L, 86_400L);
        assertThat(redis.opsForValue().get("signup_email:{mia@example.test}")).isEqualTo(mia.signupId().toString());
        assertThat(ttl("signup_email:{mia@example.test}")).isBetween(86_390L, 86_400L);
        assertThat(ttl("code_cooldown:{mia@example.test}")).isBetween(50L, 60L);
        assertThat(redis.opsForValue().get("code_count:{mia@example.test}")).isEqualTo("1");
        assertThat(ttl("code_count:{mia@example.test}")).isBetween(3590L, 3600L);
    }

    @Test
    void ac6_aSecondSendWithinTheCooldownWaitsTheTimeLeft() {
        store.sendCode(pending("mia@example.test", "mia_k"), "h1");
        redis.expire("code_cooldown:{mia@example.test}", java.time.Duration.ofSeconds(30));   // started 30 s ago
        PendingSignup again = pending("MIA@example.test", "mia_k");

        SendResult result = store.sendCode(again, "h2");

        assertThat(result).isInstanceOf(SendResult.TooSoon.class);
        assertThat(((SendResult.TooSoon) result).retryAfterSec()).isBetween(28, 30);
        assertThat(redis.hasKey(SignupStore.signupKey(again.signupId()))).isFalse();   // nothing changed
        assertThat(redis.opsForValue().get("code_count:{mia@example.test}")).isEqualTo("1");
    }

    @Test
    void theSixthCodeInAnHourIsTheLimit() {
        for (int i = 1; i <= 5; i++) {
            assertThat(store.sendCode(pending("mia@example.test", "mia_k"), "h" + i)).isEqualTo(new SendResult.Sent(i));
            redis.delete("code_cooldown:{mia@example.test}");   // as if 60 s had passed
        }

        SendResult sixth = store.sendCode(pending("mia@example.test", "mia_k"), "h6");

        assertThat(sixth).isInstanceOf(SendResult.Limit.class);
        assertThat(((SendResult.Limit) sixth).retryAfterSec()).isBetween(3590, 3600);
        assertThat(redis.opsForValue().get("code_count:{mia@example.test}")).isEqualTo("5");
    }

    @Test
    void theLimitsAreTheSettings() {
        store = storeWith(TestSignupSettings.withCode(new AccountSignupProperties.Code(6, 300, 10, 2, 5, 5)));
        PendingSignup mia = pending("mia@example.test", "mia_k");
        store.sendCode(mia, "h1");
        assertThat(ttl("code_cooldown:{mia@example.test}")).isBetween(5L, 10L);
        assertThat(redis.opsForHash().get(SignupStore.signupKey(mia.signupId()), "codeExpiresAt"))
                .isEqualTo(String.valueOf(NOW.plusSeconds(300).toEpochMilli()));
        redis.delete("code_cooldown:{mia@example.test}");
        store.sendCode(pending("mia@example.test", "mia_k"), "h2");
        redis.delete("code_cooldown:{mia@example.test}");

        assertThat(store.sendCode(pending("mia@example.test", "mia_k"), "h3")).isInstanceOf(SendResult.Limit.class);
    }

    @Test
    void aNewerSignupReplacesTheOlderOneOfTheSameEmail() {   // FR-SU-12
        PendingSignup older = pending("mia@example.test", "mia_k");
        store.sendCode(older, "h1");
        redis.delete("code_cooldown:{mia@example.test}");
        PendingSignup newer = pending("Mia@Example.TEST", "mia_k2");

        store.sendCode(newer, "h2");

        Map<Object, Object> old = redis.opsForHash().entries(SignupStore.signupKey(older.signupId()));
        assertThat(old).containsEntry("replacedBy", newer.signupId().toString())
                .doesNotContainKeys("codeHash", "codeExpiresAt").containsKey("email");   // kept for SIGNUP_REPLACED
        assertThat(redis.opsForValue().get("signup_email:{mia@example.test}")).isEqualTo(newer.signupId().toString());
        assertThat(redis.opsForHash().get(SignupStore.signupKey(newer.signupId()), "codeHash")).isEqualTo("h2");
    }

    @Test
    void otherEmailsHaveTheirOwnLimits() {
        store.sendCode(pending("mia@example.test", "mia_k"), "h1");

        assertThat(store.sendCode(pending("tom@example.test", "tom_k"), "h2")).isEqualTo(new SendResult.Sent(1));
    }

    // ── undo_send (AC-5: the hourly count is unchanged) ───────────────────────

    @Test
    void ac5_undoGivesTheSendBackToTheLimits() {
        PendingSignup mia = pending("mia@example.test", "mia_k");
        store.sendCode(mia, "h1");

        store.undoSend(mia.signupId(), mia.email());

        assertThat(redis.keys("*")).isEmpty();   // no sign-up, no pointer, no cooldown, count back to nothing
        assertThat(store.sendCode(pending("mia@example.test", "mia_k"), "h2")).isEqualTo(new SendResult.Sent(1));
    }

    @Test
    void undoKeepsTheEarlierCodesOfTheHour() {
        store.sendCode(pending("mia@example.test", "mia_k"), "h1");
        redis.delete("code_cooldown:{mia@example.test}");
        PendingSignup second = pending("mia@example.test", "mia_k");
        store.sendCode(second, "h2");

        store.undoSend(second.signupId(), second.email());

        assertThat(redis.opsForValue().get("code_count:{mia@example.test}")).isEqualTo("1");
        assertThat(ttl("code_count:{mia@example.test}")).isPositive();
        assertThat(redis.hasKey("signup_email:{mia@example.test}")).isFalse();   // it pointed to the undone one
    }

    @Test
    void undoLeavesAPointerToANewerSignupAlone() {
        PendingSignup mia = pending("mia@example.test", "mia_k");
        store.sendCode(mia, "h1");
        redis.opsForValue().set("signup_email:{mia@example.test}", "someone-newer");

        store.undoSend(mia.signupId(), mia.email());

        assertThat(redis.opsForValue().get("signup_email:{mia@example.test}")).isEqualTo("someone-newer");
    }

    // ── the username hold (D1 a) ──────────────────────────────────────────────

    @Test
    void aFreeUsernameIsHeldForTenMinutesIgnoringCapitals() {
        UUID id = Ids.newId();

        assertThat(store.holdUsername("John_1", "mia@example.test", id)).isTrue();

        assertThat(redis.opsForValue().get("username:{john_1}")).isEqualTo(id.toString());
        assertThat(ttl("username:{john_1}")).isBetween(590L, 600L);
        assertThat(store.holdUsername("JOHN_1", "tom@example.test", Ids.newId())).isFalse();   // NFR-DI-01
    }

    @Test
    void theSameEmailSubmittingAgainTakesItsOwnHoldOver() {   // a corrected resubmit isn't blocked
        PendingSignup first = pending("mia@example.test", "mia_k");
        assertThat(store.holdUsername(first.username(), first.email(), first.signupId())).isTrue();
        store.sendCode(first, "h1");
        UUID second = Ids.newId();

        assertThat(store.holdUsername("Mia_K", "MIA@example.test", second)).isTrue();

        assertThat(redis.opsForValue().get("username:{mia_k}")).isEqualTo(second.toString());
    }

    @Test
    void anotherEmailCantTakeAHoldOver() {
        PendingSignup mia = pending("mia@example.test", "mia_k");
        store.holdUsername(mia.username(), mia.email(), mia.signupId());
        store.sendCode(mia, "h1");

        assertThat(store.holdUsername("mia_k", "tom@example.test", Ids.newId())).isFalse();
        assertThat(redis.opsForValue().get("username:{mia_k}")).isEqualTo(mia.signupId().toString());
    }

    @Test
    void theHoldIsTheSettingsLength() {
        store = storeWith(new AccountSignupProperties(TestSignupSettings.defaults().password(),
                new AccountSignupProperties.Name(50), new AccountSignupProperties.Username("^[a-z_0-9]+$"),
                TestSignupSettings.CODE, new AccountSignupProperties.Signup(24, 120)));

        store.holdUsername("mia_k", "mia@example.test", Ids.newId());

        assertThat(ttl("username:{mia_k}")).isBetween(110L, 120L);
    }

    @Test
    void releaseDeletesOnlyItsOwnHold() {
        UUID mine = Ids.newId();
        store.holdUsername("mia_k", "mia@example.test", mine);
        UUID other = Ids.newId();

        store.releaseUsername("mia_k", other);
        assertThat(redis.hasKey("username:{mia_k}")).isTrue();

        store.releaseUsername("Mia_K", mine);
        assertThat(redis.hasKey("username:{mia_k}")).isFalse();
    }

    @Test
    void twoPeopleHoldingOneFreeUsernameAtOnceExactlyOneWins() throws Exception {   // AC-8's Redis part
        int people = 20;
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Boolean>> tries = new ArrayList<>();
        for (int i = 0; i < people; i++) {
            String email = "person" + i + "@example.test";
            tries.add(() -> {
                start.await();
                return store.holdUsername("popular", email, Ids.newId());
            });
        }
        ExecutorService pool = Executors.newFixedThreadPool(people);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (Callable<Boolean> each : tries) {
                results.add(pool.submit(each));
            }
            start.countDown();
            int won = 0;
            for (Future<Boolean> result : results) {
                won += result.get() ? 1 : 0;
            }
            assertThat(won).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    // ── what Redis holds ──────────────────────────────────────────────────────

    @Test
    void noKeyOrValueHoldsTheCode() {
        String code = "481516";
        PendingSignup mia = pending("mia@example.test", "mia_k");
        store.sendCode(mia, SignupCodes.hash(mia.signupId(), code));

        Set<String> keys = redis.keys("*");
        assertThat(keys).noneMatch(key -> key.contains(code));
        assertThat(redis.opsForHash().values(SignupStore.signupKey(mia.signupId())))
                .noneMatch(value -> String.valueOf(value).contains(code));
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static SignupStore storeWith(AccountSignupProperties settings) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(NOW, ZoneOffset.UTC));
        return new SignupStore(redis, settings, beans.getBeanProvider(Clock.class));
    }

    private static PendingSignup pending(String email, String username) {
        return new PendingSignup(Ids.newId(), "Mia", "Kim", username, email, "$argon2id$fake");
    }

    private static long ttl(String key) {
        Long seconds = redis.getExpire(key);
        return seconds == null ? -3 : seconds;
    }
}
