package com.sparta.account.login;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.sparta.account.login.LoginStore.Failure;
import com.sparta.account.signup.TestRedis;

/** record_failure and login_ok on a real Redis (ACC-06): the lockout per email and the clean-up after a login. */
@Testcontainers
class LoginStoreTest {

    @Container
    static GenericContainer<?> container = TestRedis.create();

    static final String EMAIL = "Mia@Example.test";
    static final String FAIL = "fail:{mia@example.test}";
    static final String LOCK = "lock:{mia@example.test}";

    static StringRedisTemplate redis;
    LoginStore store;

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
        store = storeWith(5, 900);
    }

    // ── record_failure (FR-LI-03) ────────────────────────────────────────────

    @Test
    void ac3_fourFailuresAreCounted_theFifthLocksFor15MinutesAndClearsTheCount() {
        for (int left = 4; left >= 1; left--) {
            assertThat(store.recordFailure(EMAIL)).isEqualTo(new Failure.Counted(left));
        }
        assertThat(store.lockedFor(EMAIL)).isEmpty();

        assertThat(store.recordFailure(EMAIL)).isEqualTo(new Failure.Locked(900));

        assertThat(redis.getExpire(LOCK)).isBetween(898L, 900L);
        assertThat(redis.hasKey(FAIL)).isFalse();
        assertThat(store.lockedFor(EMAIL).getAsLong()).isBetween(898L, 900L);
    }

    @Test
    void theCountLives15MinutesFromTheFirstFailure() {
        store.recordFailure(EMAIL);
        redis.expire(FAIL, Duration.ofSeconds(300));   // 10 minutes later
        store.recordFailure(EMAIL);

        assertThat(redis.getExpire(FAIL)).as("not renewed").isBetween(298L, 300L);
        assertThat(redis.opsForValue().get(FAIL)).isEqualTo("2");
    }

    @Test
    void aCountWithoutAnEndGetsOne() {
        redis.opsForValue().set(FAIL, "2");
        store.recordFailure(EMAIL);
        assertThat(redis.getExpire(FAIL)).isBetween(898L, 900L);
    }

    @Test
    void ac4_tenParallelFailuresLockAfterExactlyFive() throws Exception {
        List<Failure> results = new ArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            List<Future<Failure>> tries = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                tries.add(pool.submit(() -> {
                    start.await();
                    return store.recordFailure(EMAIL);
                }));
            }
            start.countDown();
            for (Future<Failure> attempt : tries) {
                results.add(attempt.get());
            }
        }

        assertThat(results).filteredOn(Failure.Counted.class::isInstance)
                .extracting(r -> ((Failure.Counted) r).left()).containsExactlyInAnyOrder(4, 3, 2, 1);
        assertThat(results).filteredOn(Failure.Locked.class::isInstance).hasSize(6);
        assertThat(redis.hasKey(LOCK)).isTrue();
        assertThat(redis.hasKey(FAIL)).as("the 6 after the lock are not counted").isFalse();
    }

    @Test
    void aFailureWhileLockedIsNotCountedAndKeepsTheLocksEnd() {
        redis.opsForValue().set(LOCK, "1", Duration.ofSeconds(400));

        assertThat(store.recordFailure(EMAIL)).isEqualTo(new Failure.Locked(400));
        assertThat(redis.hasKey(FAIL)).isFalse();
        assertThat(redis.getExpire(LOCK)).isBetween(398L, 400L);
    }

    @Test
    void aLockWithoutAnEndCountsAsAFullOne() {
        redis.opsForValue().set(LOCK, "1");

        assertThat(store.lockedFor(EMAIL)).hasValue(900);
        assertThat(store.recordFailure(EMAIL)).isEqualTo(new Failure.Locked(900));
    }

    @Test
    void theSettingsAreUsed() {
        store = storeWith(2, 60);
        assertThat(store.recordFailure(EMAIL)).isEqualTo(new Failure.Counted(1));
        assertThat(store.recordFailure(EMAIL)).isEqualTo(new Failure.Locked(60));
        assertThat(redis.getExpire(LOCK)).isBetween(58L, 60L);
    }

    @Test
    void anEmailInOtherCapitalsOrWithSpacesIsTheSameEmail() {
        store.recordFailure("  MIA@example.TEST ");
        store.recordFailure(EMAIL);
        assertThat(redis.opsForValue().get(FAIL)).isEqualTo("2");
    }

    @Test
    void anotherEmailHasItsOwnCount() {
        store.recordFailure(EMAIL);
        assertThat(store.recordFailure("ann@example.test")).isEqualTo(new Failure.Counted(4));
    }

    // ── login_ok (FR-LI-03 "in a row", FR-FP-13) ─────────────────────────────

    @Test
    void ac5_aLoginStartsTheCountAgain() {
        for (int i = 0; i < 3; i++) {
            store.recordFailure(EMAIL);
        }
        store.loginOk(EMAIL);

        assertThat(store.recordFailure(EMAIL)).isEqualTo(new Failure.Counted(4));
        assertThat(store.recordFailure(EMAIL)).isEqualTo(new Failure.Counted(3));
    }

    @Test
    void ac8_aLoginEndsAPendingResetWithItsPointer() {
        redis.opsForHash().put("reset:{mia@example.test}", "resetId", "0193f6a2-2c1e-7b3d-9a10-5e8f2c7d4b61");
        redis.opsForHash().put("reset:{mia@example.test}", "codeHash", "abc");
        redis.opsForValue().set("reset_id:{0193f6a2-2c1e-7b3d-9a10-5e8f2c7d4b61}", "mia@example.test");
        redis.opsForValue().set("code_count:{mia@example.test}", "2");

        store.loginOk(EMAIL);

        assertThat(redis.hasKey("reset:{mia@example.test}")).isFalse();
        assertThat(redis.hasKey("reset_id:{0193f6a2-2c1e-7b3d-9a10-5e8f2c7d4b61}")).isFalse();
        assertThat(redis.hasKey("code_count:{mia@example.test}")).as("the hourly code limit stays").isTrue();
    }

    @Test
    void aLoginWithNothingToCleanChangesNothing() {
        redis.opsForValue().set("fail:{ann@example.test}", "3");
        store.loginOk(EMAIL);
        assertThat(redis.opsForValue().get("fail:{ann@example.test}")).isEqualTo("3");
    }

    @Test
    void aLoginDoesNotLiftALock() {   // only a password reset does (FR-FP-07, ACC-09)
        redis.opsForValue().set(LOCK, "1", Duration.ofSeconds(400));
        store.loginOk(EMAIL);
        assertThat(redis.hasKey(LOCK)).isTrue();
    }

    // ── the email in keys and logs ───────────────────────────────────────────

    @Test
    void theNormalEmailIsTrimmedAndInLowerCase() {
        assertThat(LoginStore.normal("  Mia@Example.TEST\t")).isEqualTo("mia@example.test");
        assertThat(LoginStore.normal("ÄNN@example.test")).isEqualTo("änn@example.test");
    }

    @Test
    void theEmailHashIs16HexCharactersTheSameForOneEmailAndHidesIt() {
        String hash = LoginStore.emailHash(EMAIL);

        assertThat(hash).matches("[0-9a-f]{16}");
        assertThat(LoginStore.emailHash(" mia@EXAMPLE.test ")).isEqualTo(hash);
        assertThat(LoginStore.emailHash("ann@example.test")).isNotEqualTo(hash);
        assertThat(hash).doesNotContain("mia");
    }

    private static LoginStore storeWith(int maxFailures, int lockSec) {
        return new LoginStore(redis, new AccountLoginProperties(new AccountLoginProperties.Login(maxFailures, lockSec)));
    }
}
