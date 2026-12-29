package com.sparta.account.reset;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

import com.sparta.account.reset.ResetStore.ResendAnswer;
import com.sparta.account.reset.ResetStore.Taken;
import com.sparta.account.reset.ResetStore.VerifyAnswer;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.SendResult;
import com.sparta.account.signup.SignupCodes;
import com.sparta.account.signup.TestRedis;
import com.sparta.account.signup.TestSignupSettings;
import com.sparta.platform.core.id.Ids;

/** start_reset, resend_reset and undo_reset (ACC-08) and verify_reset (ACC-09) on a real Redis. */
@Testcontainers
class ResetStoreTest {

    @Container
    static GenericContainer<?> container = TestRedis.create();

    static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");
    static final String EMAIL = "Mia@Example.test";
    static final String RESET = "reset:{mia@example.test}";
    static final String COOLDOWN = "code_cooldown:{mia@example.test}";
    static final String COUNT = "code_count:{mia@example.test}";

    static StringRedisTemplate redis;
    ResetStore store;
    UUID userId;
    UUID resetId;

    @BeforeAll
    static void connect() {
        redis = TestRedis.template(container);
    }

    @AfterAll
    static void disconnect() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @BeforeEach
    void emptyRedis() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(NOW, ZoneOffset.UTC));
        store = new ResetStore(redis, TestSignupSettings.defaults(),
                new AccountResetProperties(new AccountResetProperties.Reset(600)), beans.getBeanProvider(Clock.class));
        userId = Ids.newId();
        resetId = Ids.newId();
    }

    // ── start_reset ───────────────────────────────────────────────────────────

    @Test
    void aRealResetIsStoredForAnHourWithItsCodeAndUsesTheSharedLimits() {
        assertThat(store.start(resetId, EMAIL, userId, "real-hash")).isEqualTo(new SendResult.Sent(1));

        assertThat(redis.opsForHash().entries(RESET)).isEqualTo(Map.of("resetId", resetId.toString(),
                "userId", userId.toString(), "decoy", "0", "codeHash", "real-hash",
                "codeExpiresAt", String.valueOf(NOW.plusSeconds(600).toEpochMilli()), "tries", "0", "used", "0"));
        assertThat(ttl(RESET)).isBetween(3590L, 3600L);
        assertThat(redis.opsForValue().get(idKey(resetId))).isEqualTo("mia@example.test");
        assertThat(ttl(idKey(resetId))).isBetween(3590L, 3600L);
        assertThat(ttl(COOLDOWN)).isBetween(50L, 60L);
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("1");
        assertThat(ttl(COUNT)).isBetween(3590L, 3600L);
        assertThat(store.emailOf(resetId)).isEqualTo("mia@example.test");
    }

    @Test
    void aDecoyIsStoredTheSameWayWithARandomHashAndNoUser() {
        assertThat(store.start(resetId, EMAIL, null, "ignored")).isEqualTo(new SendResult.Sent(1));

        Map<Object, Object> hash = redis.opsForHash().entries(RESET);
        assertThat(hash.keySet()).containsExactlyInAnyOrder("resetId", "userId", "decoy", "codeHash",
                "codeExpiresAt", "tries", "used");
        assertThat(hash).containsEntry("decoy", "1").containsEntry("userId", "");
        assertThat(hash.get("codeHash").toString()).matches("[0-9a-f]{64}").isNotEqualTo("ignored");
        assertThat(ttl(RESET)).isBetween(3590L, 3600L);
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("1");   // a decoy counts too: limits reveal nothing
    }

    @Test
    void withinTheCooldownNothingChangesAndTheCurrentResetStays() {
        store.start(resetId, EMAIL, userId, "first");
        UUID second = Ids.newId();

        SendResult result = store.start(second, EMAIL, userId, "second");

        assertThat(result).isInstanceOf(SendResult.TooSoon.class);
        assertThat(((SendResult.TooSoon) result).retryAfterSec()).isBetween(58, 60);
        assertThat(redis.opsForHash().get(RESET, "resetId")).isEqualTo(resetId.toString());
        assertThat(redis.hasKey(idKey(second))).isFalse();
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("1");
    }

    @Test
    void fiveCodesThisHourOfSignUpAndResetTogetherIsTheLimit() {
        redis.opsForValue().set(COUNT, "5", Duration.ofMinutes(25));   // e.g. sign-up codes for the same email

        SendResult result = store.start(resetId, EMAIL, userId, "hash");

        assertThat(result).isInstanceOf(SendResult.Limit.class);
        assertThat(((SendResult.Limit) result).retryAfterSec()).isBetween(1490, 1500);
        assertThat(redis.hasKey(RESET)).isFalse();
        assertThat(redis.hasKey(idKey(resetId))).isFalse();
        assertThat(redis.hasKey(COOLDOWN)).isFalse();
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("5");
    }

    @Test
    void aNewerResetReplacesTheOlderOneWhoseIdStillPointsToTheEmail() {
        store.start(resetId, EMAIL, userId, "first");
        redis.opsForHash().put(RESET, "tries", "3");
        redis.opsForHash().put(RESET, "used", "1");
        redis.delete(COOLDOWN);
        UUID newer = Ids.newId();

        assertThat(store.start(newer, "mia@EXAMPLE.test", userId, "second")).isEqualTo(new SendResult.Sent(2));

        assertThat(redis.opsForHash().entries(RESET)).containsEntry("resetId", newer.toString())
                .containsEntry("codeHash", "second").containsEntry("tries", "0").containsEntry("used", "0");
        assertThat(redis.opsForValue().get(idKey(resetId))).isEqualTo("mia@example.test");   // CODE_REPLACED, ACC-09
        assertThat(redis.opsForValue().get(idKey(newer))).isEqualTo("mia@example.test");
    }

    @Test
    void twoStartsAtOnceStoreExactlyOne() throws Exception {
        int starts = 8;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<SendResult>> results = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(starts)) {
            for (int i = 0; i < starts; i++) {
                UUID id = Ids.newId();
                results.add(threads.submit(() -> {
                    go.await();
                    return store.start(id, EMAIL, userId, "hash-" + id);
                }));
            }
            go.countDown();
            int sent = 0;
            for (Future<SendResult> result : results) {
                sent += result.get() instanceof SendResult.Sent ? 1 : 0;
            }
            assertThat(sent).isEqualTo(1);
        }
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("1");
    }

    // ── resend_reset ──────────────────────────────────────────────────────────

    @Test
    void aResendOfARealResetStoresTheNewCodeWithTenMinutesAndFiveTriesAgain() {
        store.start(resetId, EMAIL, userId, "old");
        redis.opsForHash().put(RESET, "tries", "4");
        redis.expire(RESET, Duration.ofMinutes(50));   // started 10 minutes ago
        redis.delete(COOLDOWN);

        assertThat(store.resend(resetId, "new")).isEqualTo(new ResendAnswer.Sent(2, userId, false));

        assertThat(redis.opsForHash().entries(RESET)).containsEntry("codeHash", "new").containsEntry("tries", "0")
                .containsEntry("codeExpiresAt", String.valueOf(NOW.plusSeconds(600).toEpochMilli()))
                .containsEntry("resetId", resetId.toString());
        assertThat(ttl(RESET)).isBetween(2990L, 3000L);   // its own hour, unchanged
        assertThat(ttl(COOLDOWN)).isBetween(50L, 60L);
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("2");
    }

    @Test
    void aResendOfADecoyRunsTheSameStepsButStoresARandomHash() {
        store.start(resetId, EMAIL, null, "ignored");
        redis.delete(COOLDOWN);

        assertThat(store.resend(resetId, "real-looking")).isEqualTo(new ResendAnswer.Sent(2, null, true));

        String hash = redis.opsForHash().get(RESET, "codeHash").toString();
        assertThat(hash).matches("[0-9a-f]{64}").isNotEqualTo("real-looking");
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("2");
    }

    @Test
    void anUnknownOrReplacedResetIsNotFoundAndNothingChanges() {
        assertThat(store.resend(resetId, "x")).isEqualTo(new ResendAnswer.NotFound());

        store.start(resetId, EMAIL, userId, "first");
        redis.delete(COOLDOWN);
        UUID newer = Ids.newId();
        store.start(newer, EMAIL, userId, "second");
        redis.delete(COOLDOWN);

        assertThat(store.resend(resetId, "x")).isEqualTo(new ResendAnswer.NotFound());
        assertThat(redis.opsForHash().get(RESET, "codeHash")).isEqualTo("second");
        assertThat(redis.hasKey(COOLDOWN)).isFalse();
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("2");
    }

    @Test
    void aResendWithinTheCooldownWaitsTheTimeLeftForRealAndDecoyAlike() {
        store.start(resetId, EMAIL, userId, "real");
        UUID decoy = Ids.newId();
        String other = "Ana@Example.test";
        store.start(decoy, other, null, "ignored");

        ResendAnswer real = store.resend(resetId, "new");
        ResendAnswer fake = store.resend(decoy, "new");

        assertThat(real).isInstanceOf(ResendAnswer.TooSoon.class);
        assertThat(fake).isInstanceOf(ResendAnswer.TooSoon.class);
        assertThat(((ResendAnswer.TooSoon) real).retryAfterSec()).isBetween(58, 60);
        assertThat(redis.opsForHash().get(RESET, "codeHash")).isEqualTo("real");
    }

    @Test
    void aResendAtTheHourlyLimitIsRefusedAndNothingChanges() {
        store.start(resetId, EMAIL, userId, "real");
        redis.delete(COOLDOWN);
        redis.opsForValue().set(COUNT, "5", Duration.ofMinutes(40));

        ResendAnswer answer = store.resend(resetId, "new");

        assertThat(answer).isInstanceOf(ResendAnswer.Limit.class);
        assertThat(((ResendAnswer.Limit) answer).retryAfterSec()).isBetween(2390, 2400);
        assertThat(redis.opsForHash().get(RESET, "codeHash")).isEqualTo("real");
        assertThat(redis.hasKey(COOLDOWN)).isFalse();
    }

    // ── undo_reset ────────────────────────────────────────────────────────────

    @Test
    void anUndoDropsTheCodeAndGivesTheSendBackButKeepsTheReset() {
        redis.opsForValue().set(COUNT, "2", Duration.ofMinutes(30));   // two codes earlier this hour
        store.start(resetId, EMAIL, userId, "real");

        store.undo(resetId, EMAIL);

        assertThat(redis.opsForHash().entries(RESET)).doesNotContainKeys("codeHash", "codeExpiresAt")
                .containsEntry("resetId", resetId.toString());
        assertThat(redis.hasKey(idKey(resetId))).isTrue();
        assertThat(redis.hasKey(COOLDOWN)).isFalse();
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("2");

        store.resend(resetId, "again");   // the person can resend from the same screen
        assertThat(redis.opsForHash().get(RESET, "codeHash")).isEqualTo("again");
    }

    @Test
    void anUndoOfTheOnlyCodeOfTheHourRemovesTheCount() {
        store.start(resetId, EMAIL, userId, "real");

        store.undo(resetId, EMAIL);

        assertThat(redis.hasKey(COUNT)).isFalse();
    }

    @Test
    void anUndoOfAnOlderResetLeavesTheNewerOneAndItsLimitsAlone() {
        store.start(resetId, EMAIL, userId, "first");
        redis.delete(COOLDOWN);
        UUID newer = Ids.newId();
        store.start(newer, EMAIL, userId, "second");

        store.undo(resetId, EMAIL);

        assertThat(redis.opsForHash().get(RESET, "codeHash")).isEqualTo("second");
        assertThat(redis.hasKey(COOLDOWN)).isTrue();
        assertThat(redis.opsForValue().get(COUNT)).isEqualTo("2");
    }

    // ── verify_reset (ACC-09) ────────────────────────────────────────────────────

    @Test
    void ac1_theRightCodeMarksTheResetUsedAndStoresTheTokenFor600Seconds() {
        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));
        String token = RefreshTokens.hash("the-token");

        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), token))
                .isEqualTo(new VerifyAnswer.Verified(userId));

        assertThat(redis.opsForHash().entries(RESET)).containsEntry("used", "1")
                .doesNotContainKeys("codeHash", "codeExpiresAt");
        String tokenKey = "reset_tok:{" + token + "}";
        assertThat(redis.opsForHash().entries(tokenKey))
                .isEqualTo(Map.of("userId", userId.toString(), "resetId", resetId.toString()));
        assertThat(ttl(tokenKey)).isBetween(590L, 600L);
    }

    @Test
    void ac2_theSameCodeAgainIsAlreadyUsedAndMakesNoSecondToken() {
        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));
        store.verify(resetId, SignupCodes.hash(resetId, "123456"), RefreshTokens.hash("first"));

        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), RefreshTokens.hash("second")))
                .isEqualTo(new VerifyAnswer.Used());
        assertThat(redis.hasKey("reset_tok:{" + RefreshTokens.hash("second") + "}")).isFalse();
    }

    @Test
    void ac3_fiveWrongCodesKillTheCodeAndTheRightOneThenIsExpired() {
        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));

        for (int left = 4; left >= 0; left--) {
            assertThat(store.verify(resetId, SignupCodes.hash(resetId, "000000"), RefreshTokens.hash("t")))
                    .isEqualTo(new VerifyAnswer.Wrong(left));
        }

        assertThat(redis.opsForHash().hasKey(RESET, "codeHash")).isFalse();
        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), RefreshTokens.hash("t")))
                .isEqualTo(new VerifyAnswer.Expired());
        assertThat(redis.keys("reset_tok:*")).isEmpty();
    }

    @Test
    void aCodePastItsTenMinutesIsExpiredAndUsesNoTry() {
        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));
        redis.opsForHash().put(RESET, "codeExpiresAt", String.valueOf(NOW.toEpochMilli()));   // now: just over

        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), RefreshTokens.hash("t")))
                .isEqualTo(new VerifyAnswer.Expired());
        assertThat(redis.opsForHash().get(RESET, "tries")).isEqualTo("0");
    }

    @Test
    void aCodeWhoseEmailFailedIsExpired() {   // undo_reset took the code away
        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));
        store.undo(resetId, EMAIL);

        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), RefreshTokens.hash("t")))
                .isEqualTo(new VerifyAnswer.Expired());
    }

    @Test
    void ac4_aReplacedResetIsReplacedEvenWithItsOwnCode() {
        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));
        redis.delete(COOLDOWN);
        UUID newer = Ids.newId();
        store.start(newer, EMAIL, userId, SignupCodes.hash(newer, "654321"));

        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), RefreshTokens.hash("t")))
                .isEqualTo(new VerifyAnswer.Replaced());
        assertThat(redis.opsForHash().get(RESET, "tries")).isEqualTo("0");   // the newer one's tries untouched
    }

    @Test
    void ac6_anUnknownResetOrOneALoginEndedIsNotFound() {
        assertThat(store.verify(resetId, "x", RefreshTokens.hash("t"))).isEqualTo(new VerifyAnswer.NotFound());

        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));
        redis.delete(RESET);   // login_ok (FR-FP-13) or the hour over; the id's pointer may still be there
        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), RefreshTokens.hash("t")))
                .isEqualTo(new VerifyAnswer.NotFound());

        redis.delete(idKey(resetId));
        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), RefreshTokens.hash("t")))
                .isEqualTo(new VerifyAnswer.NotFound());
    }

    @Test
    void ac5_aDecoyAnswersLikeARealResetAndNeverGivesAToken() {
        store.start(resetId, EMAIL, null, "ignored");

        for (int left = 4; left >= 0; left--) {
            assertThat(store.verify(resetId, SignupCodes.hash(resetId, String.format("%06d", left)),
                    RefreshTokens.hash("t"))).isEqualTo(new VerifyAnswer.Wrong(left));
        }
        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), RefreshTokens.hash("t")))
                .isEqualTo(new VerifyAnswer.Expired());
        assertThat(redis.keys("reset_tok:*")).isEmpty();
    }

    @Test
    void twoDevicesWithTheRightCodeAtOnceGetOneTokenAndAlreadyUsed() throws Exception {
        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));
        int devices = 8;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<VerifyAnswer>> answers = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(devices)) {
            for (int i = 0; i < devices; i++) {
                String token = RefreshTokens.hash("token-" + i);
                answers.add(threads.submit(() -> {
                    go.await();
                    return store.verify(resetId, SignupCodes.hash(resetId, "123456"), token);
                }));
            }
            go.countDown();
            List<VerifyAnswer> all = new ArrayList<>();
            for (Future<VerifyAnswer> answer : answers) {
                all.add(answer.get());
            }
            assertThat(all).containsOnlyOnce(new VerifyAnswer.Verified(userId));
            assertThat(all).filteredOn(VerifyAnswer.Used.class::isInstance).hasSize(devices - 1);
        }
        assertThat(redis.keys("reset_tok:*")).hasSize(1);
    }

    // ── take, restore and end (ACC-10) ───────────────────────────────────────────

    @Test
    void aTakenTokenIsGoneAndGivesItsUserItsResetAndWhenItWouldEnd() {
        String token = verifiedToken();

        Optional<Taken> taken = store.take(token);

        assertThat(taken).hasValueSatisfying(t -> {
            assertThat(t.userId()).isEqualTo(userId);
            assertThat(t.resetId()).isEqualTo(resetId);
            assertThat(t.expiresAt()).isBetween(NOW.plusSeconds(590), NOW.plusSeconds(600));
        });
        assertThat(redis.hasKey(ResetStore.tokenKey(token))).isFalse();
        assertThat(store.take(token)).isEmpty();   // single use (FR-FP-12)
    }

    @Test
    void anUnknownTokenIsNotTaken() {
        assertThat(store.take(RefreshTokens.hash("never-made"))).isEmpty();
    }

    @Test
    void twoCompletesAtOnceTakeTheTokenOnce() throws Exception {   // a double click
        String token = verifiedToken();
        int clicks = 8;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Optional<Taken>>> answers = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(clicks)) {
            for (int i = 0; i < clicks; i++) {
                answers.add(threads.submit(() -> {
                    go.await();
                    return store.take(token);
                }));
            }
            go.countDown();
            int got = 0;
            for (Future<Optional<Taken>> answer : answers) {
                got += answer.get().isPresent() ? 1 : 0;
            }
            assertThat(got).isEqualTo(1);
        }
    }

    @Test
    void aRestoredTokenWorksAgainForOnlyTheTimeItHadLeft() {   // AC-6
        String token = verifiedToken();
        Taken taken = store.take(token).orElseThrow();

        assertThat(storeAt(NOW.plusSeconds(300)).restore(token, taken)).isTrue();

        assertThat(ttl(ResetStore.tokenKey(token))).isBetween(290L, 300L);
        assertThat(store.take(token)).hasValueSatisfying(again -> {
            assertThat(again.userId()).isEqualTo(taken.userId());
            assertThat(again.resetId()).isEqualTo(taken.resetId());
        });
    }

    @Test
    void aTokenWhoseTimeIsOverIsNotRestored() {   // AC-4: an 11 minutes old token stays gone
        String token = verifiedToken();
        Taken taken = store.take(token).orElseThrow();

        assertThat(storeAt(NOW.plusSeconds(601)).restore(token, taken)).isFalse();

        assertThat(redis.hasKey(ResetStore.tokenKey(token))).isFalse();
    }

    @Test
    void endingAResetEndsTheLockoutThePendingResetAndBothPointers() {   // FR-FP-07, FR-FP-13
        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));
        UUID newer = Ids.newId();   // a newer request after the code: its reset is pending too
        redis.delete(COOLDOWN);
        store.start(newer, EMAIL, userId, SignupCodes.hash(newer, "654321"));
        redis.opsForValue().set("fail:{mia@example.test}", "4");
        redis.opsForValue().set("lock:{mia@example.test}", "1");
        redis.opsForValue().set("fail:{other@example.test}", "2");

        store.end(EMAIL, resetId);

        // the send limits are the email's, not the reset's: they stay (FR-SU-14)
        assertThat(redis.keys("*")).containsExactlyInAnyOrder(COOLDOWN, COUNT, "fail:{other@example.test}");
    }

    @Test
    void endingWithNothingPendingChangesNothingElse() {
        redis.opsForValue().set("fail:{other@example.test}", "2");

        store.end(EMAIL, resetId);

        assertThat(redis.keys("*")).containsExactly("fail:{other@example.test}");
    }

    /** A reset of EMAIL whose right code made a token, as ACC-09 leaves it; returns the token's hash. */
    String verifiedToken() {
        store.start(resetId, EMAIL, userId, SignupCodes.hash(resetId, "123456"));
        String token = RefreshTokens.hash("the-token");
        assertThat(store.verify(resetId, SignupCodes.hash(resetId, "123456"), token))
                .isEqualTo(new VerifyAnswer.Verified(userId));
        return token;
    }

    /** The same store on a clock at {@code now}. */
    ResetStore storeAt(Instant now) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(now, ZoneOffset.UTC));
        return new ResetStore(redis, TestSignupSettings.defaults(),
                new AccountResetProperties(new AccountResetProperties.Reset(600)), beans.getBeanProvider(Clock.class));
    }

    @Test
    void aRandomHashHasTheFormOfARealOneAndNeverRepeats() {
        assertThat(ResetStore.randomHash()).matches("[0-9a-f]{64}").isNotEqualTo(ResetStore.randomHash());
    }

    static String idKey(UUID id) {
        return ResetStore.resetIdKey(id);
    }

    static long ttl(String key) {
        Long seconds = redis.getExpire(key);
        return seconds == null ? -3 : seconds;
    }
}
