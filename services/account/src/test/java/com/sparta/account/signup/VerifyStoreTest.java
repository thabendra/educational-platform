package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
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

/** verify_otp and end_signup on a real Redis (ACC-04): a sign-up started with send_code, then verified. */
@Testcontainers
class VerifyStoreTest {

    @Container
    static GenericContainer<?> container = TestRedis.create();

    static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");
    static final String CODE = "482913";
    static final String EMAIL_KEY = "signup_email:{mia@example.test}";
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

    /** Mia started sign-up just now: her code is out, her username held. */
    @BeforeEach
    void miaStartedSignup() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        store = storeAt(NOW, TestSignupSettings.defaults());
        mia = new PendingSignup(Ids.newId(), "Mia", "Kim", "Mia_K", "Mia@Example.test", "$argon2id$fake");
        assertThat(store.holdUsername(mia.username(), mia.email(), mia.signupId())).isTrue();
        assertThat(store.sendCode(mia, hash(mia, CODE))).isEqualTo(new SendResult.Sent(1));
        key = SignupStore.signupKey(mia.signupId());
    }

    // ── the right code ───────────────────────────────────────────────────────

    @Test
    void ac1_theRightCodeGivesThePendingDataAsTypedAndIsThenGone() {
        assertThat(store.verifyCode(mia.signupId(), hash(mia, CODE))).isEqualTo(new VerifyResult.Verified(mia));

        assertThat(redis.opsForHash().hasKey(key, "codeHash")).isFalse();
        assertThat(redis.opsForHash().hasKey(key, "codeExpiresAt")).isFalse();
        assertThat(redis.hasKey(key)).as("the hash stays until end_signup").isTrue();
    }

    @Test
    void theSameRightCodeTwice_doubleClick_isExpiredTheSecondTime() {
        assertThat(store.verifyCode(mia.signupId(), hash(mia, CODE))).isInstanceOf(VerifyResult.Verified.class);
        assertThat(store.verifyCode(mia.signupId(), hash(mia, CODE))).isEqualTo(new VerifyResult.Expired());
    }

    @Test
    void theRightCodeAfterSomeWrongOnesStillWorks() {
        assertThat(store.verifyCode(mia.signupId(), hash(mia, "000000"))).isEqualTo(new VerifyResult.Wrong(4));
        assertThat(store.verifyCode(mia.signupId(), hash(mia, CODE))).isEqualTo(new VerifyResult.Verified(mia));
    }

    @Test
    void theCodeOfAnotherSignupIsWrongHere() {
        UUID other = Ids.newId();
        assertThat(store.verifyCode(mia.signupId(), SignupCodes.hash(other, CODE)))
                .isEqualTo(new VerifyResult.Wrong(4));
    }

    // ── wrong codes (FR-SU-08) ───────────────────────────────────────────────

    @Test
    void ac2_eachWrongCodeUsesOneTry_theFifthDeletesTheCode_thenTheRightOneIsExpired() {
        for (int left = 4; left >= 0; left--) {
            assertThat(store.verifyCode(mia.signupId(), hash(mia, "11111" + left)))
                    .isEqualTo(new VerifyResult.Wrong(left));
        }
        assertThat(redis.opsForHash().hasKey(key, "codeHash")).isFalse();
        assertThat(store.verifyCode(mia.signupId(), hash(mia, CODE))).isEqualTo(new VerifyResult.Expired());
        assertThat(store.verifyCode(mia.signupId(), hash(mia, "999999")))
                .as("no more tries counted once the code is gone").isEqualTo(new VerifyResult.Expired());
        assertThat(redis.opsForHash().get(key, "tries")).isEqualTo("5");
    }

    @Test
    void ac3_tenParallelWrongGuessesCountExactlyFive() throws Exception {
        List<VerifyResult> results = new ArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            List<Future<VerifyResult>> guesses = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                String guess = "20000" + i;
                guesses.add(pool.submit(() -> {
                    start.await();
                    return store.verifyCode(mia.signupId(), hash(mia, guess));
                }));
            }
            start.countDown();
            for (Future<VerifyResult> guess : guesses) {
                results.add(guess.get());
            }
        }

        assertThat(results).filteredOn(VerifyResult.Wrong.class::isInstance)
                .extracting(r -> ((VerifyResult.Wrong) r).triesLeft()).containsExactlyInAnyOrder(4, 3, 2, 1, 0);
        assertThat(results).filteredOn(VerifyResult.Expired.class::isInstance).hasSize(5);
        assertThat(redis.opsForHash().get(key, "tries")).isEqualTo("5");
        assertThat(redis.opsForHash().hasKey(key, "codeHash")).isFalse();
    }

    @Test
    void theWrongTriesSettingIsUsed() {
        store = storeAt(NOW, TestSignupSettings.withCode(new AccountSignupProperties.Code(6, 600, 60, 5, 5, 2)));
        assertThat(store.verifyCode(mia.signupId(), hash(mia, "000001"))).isEqualTo(new VerifyResult.Wrong(1));
        assertThat(store.verifyCode(mia.signupId(), hash(mia, "000002"))).isEqualTo(new VerifyResult.Wrong(0));
        assertThat(store.verifyCode(mia.signupId(), hash(mia, CODE))).isEqualTo(new VerifyResult.Expired());
    }

    @Test
    void aWrongTryKeepsTheSignupsOwnEnd() {
        long before = redis.getExpire(key);
        store.verifyCode(mia.signupId(), hash(mia, "000000"));
        assertThat(redis.getExpire(key)).isBetween(before - 2, before);
    }

    @Test
    void aResentCodeStartsItsTriesAgain() {
        store.verifyCode(mia.signupId(), hash(mia, "000000"));
        redis.delete("code_cooldown:{mia@example.test}");
        String fresh = "731804";
        assertThat(store.resendCode(mia.signupId(), store.pending(mia.signupId()).orElseThrow(), hash(mia, fresh)))
                .isInstanceOf(ResendResult.Sent.class);

        assertThat(store.verifyCode(mia.signupId(), hash(mia, CODE))).as("the old code no longer works")
                .isEqualTo(new VerifyResult.Wrong(4));
        assertThat(store.verifyCode(mia.signupId(), hash(mia, fresh))).isEqualTo(new VerifyResult.Verified(mia));
    }

    // ── time (FR-SU-06, FR-SU-10) ────────────────────────────────────────────

    @Test
    void ac4_aCodeOfTenMinutesIsExpired_oneSecondBeforeItStillWorks() {
        SignupStore tenMinutesOn = storeAt(NOW.plusSeconds(600), TestSignupSettings.defaults());
        assertThat(tenMinutesOn.verifyCode(mia.signupId(), hash(mia, CODE))).isEqualTo(new VerifyResult.Expired());
        assertThat(redis.opsForHash().get(key, "tries")).as("an expired code uses no try").isEqualTo("0");

        SignupStore justBefore = storeAt(NOW.plusSeconds(599), TestSignupSettings.defaults());
        assertThat(justBefore.verifyCode(mia.signupId(), hash(mia, CODE))).isInstanceOf(VerifyResult.Verified.class);
    }

    @Test
    void ac8_aSignupWhose24HoursAreOverIsNotFound() {
        assertThat(redis.getExpire(key)).as("send_code gave it 24 h").isBetween(86_390L, 86_400L);
        redis.delete(key);   // what Redis does when the 24 h are over
        assertThat(store.verifyCode(mia.signupId(), hash(mia, CODE))).isEqualTo(new VerifyResult.NotFound());
        assertThat(store.verifyCode(Ids.newId(), hash(mia, CODE))).isEqualTo(new VerifyResult.NotFound());
    }

    // ── replaced (FR-SU-12) ──────────────────────────────────────────────────

    @Test
    void ac5_aNewerSignupOfTheSameEmailMakesTheOldOneReplaced() {
        redis.delete("code_cooldown:{mia@example.test}");
        PendingSignup again = new PendingSignup(Ids.newId(), "Mia", "Kim", "Mia_K", "mia@example.test", "$argon2id$2");
        assertThat(store.sendCode(again, hash(again, "555555"))).isInstanceOf(SendResult.Sent.class);

        assertThat(store.verifyCode(mia.signupId(), hash(mia, CODE))).isEqualTo(new VerifyResult.Replaced());
        assertThat(store.verifyCode(again.signupId(), hash(again, "555555")))
                .isEqualTo(new VerifyResult.Verified(again));
    }

    // ── end_signup ───────────────────────────────────────────────────────────

    @Test
    void endSignupRemovesTheHashTheEmailPointerAndTheHold() {
        store.verifyCode(mia.signupId(), hash(mia, CODE));
        store.endSignup(mia.signupId(), mia.username(), mia.email());

        assertThat(redis.hasKey(key)).isFalse();
        assertThat(redis.hasKey(EMAIL_KEY)).isFalse();
        assertThat(redis.hasKey(HOLD)).isFalse();
        assertThat(redis.hasKey("code_count:{mia@example.test}")).as("the hourly limit stays").isTrue();
    }

    @Test
    void endSignupLeavesAPointerAndAHoldThatBelongToAnotherSignup() {
        String newer = Ids.newId().toString();
        redis.opsForValue().set(EMAIL_KEY, newer);
        redis.opsForValue().set(HOLD, newer);

        store.endSignup(mia.signupId(), "MIA_k", "MIA@example.TEST");

        assertThat(redis.hasKey(key)).isFalse();
        assertThat(redis.opsForValue().get(EMAIL_KEY)).isEqualTo(newer);
        assertThat(redis.opsForValue().get(HOLD)).isEqualTo(newer);
    }

    @Test
    void endSignupOfAGoneSignupChangesNothing() {
        store.endSignup(Ids.newId(), mia.username(), mia.email());
        assertThat(redis.hasKey(key)).isTrue();
        assertThat(redis.opsForValue().get(EMAIL_KEY)).isEqualTo(mia.signupId().toString());
        assertThat(redis.opsForValue().get(HOLD)).isEqualTo(mia.signupId().toString());
    }

    // ── broken data ──────────────────────────────────────────────────────────

    @Test
    void aRightCodeOnAHashWithoutItsDataIsAnErrorNotAnAccount() {
        redis.opsForHash().delete(key, "passwordHash");
        assertThatThrownBy(() -> store.verifyCode(mia.signupId(), hash(mia, CODE)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("without the pending data");
    }

    static String hash(PendingSignup signup, String code) {
        return SignupCodes.hash(signup.signupId(), code);
    }

    static SignupStore storeAt(Instant now, AccountSignupProperties settings) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(now, ZoneOffset.UTC));
        return new SignupStore(redis, settings, beans.getBeanProvider(Clock.class));
    }
}
