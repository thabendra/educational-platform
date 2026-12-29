package com.sparta.account.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import com.sparta.account.jwt.Role;
import com.sparta.account.session.Rotation.Expired;
import com.sparta.account.session.Rotation.Reused;
import com.sparta.account.session.Rotation.Rotated;
import com.sparta.account.signup.TestRedis;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The Lua scripts of ACC-02 on a real Redis: every branch of create_session, rotate_refresh (rotation, reuse, the one
 * repeat of CR-17) and end_sessions. The repeat rule uses the time passed in; a session's life is its key's real TTL
 * (decision D1 a), so AC-3 and AC-4 run on a store whose sessions live 2 s instead of 30 min.
 */
@Testcontainers
class SessionStoreTest {

    @Container
    static GenericContainer<?> container = TestRedis.create();

    static final Instant T = Instant.parse("2026-12-28T10:00:00Z");
    static final AccountSessionProperties CATALOGUE = AccountSessionPropertiesTest.with(1800, 2_592_000, 30);
    static final AccountSessionProperties SHORT = AccountSessionPropertiesTest.with(2, 60, 1);

    static StringRedisTemplate redis;
    final SessionStore store = new SessionStore(redis, CATALOGUE);
    final UUID user = UUID.randomUUID();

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
    }

    /** A session of the user, created at T, whose working token has this hash. Returns its sid. */
    UUID session(SessionStore on, String hash, boolean rememberMe) {
        UUID sid = UUID.randomUUID();
        on.create(sid, user, Role.CUSTOMER, hash, rememberMe, T);
        return sid;
    }

    static Instant after(long seconds) {
        return T.plusSeconds(seconds);
    }

    // ── rememberMe (ACC-12, decision D49 a) ─────────────────────────────────────

    @Test
    void aRememberMeSessionOfThisUserReadsAsRememberMe() {
        session(store, "hash-remember", true);
        session(store, "hash-plain", false);

        assertThat(store.rememberMe("hash-remember", user)).isTrue();
        assertThat(store.rememberMe("hash-plain", user)).isFalse();
    }

    @Test
    void anUnknownTokenOrAnotherUsersSessionIsNotRememberMe() {
        session(store, "hash-remember", true);

        assertThat(store.rememberMe("hash-unknown", user)).isFalse();
        assertThat(store.rememberMe("hash-remember", UUID.randomUUID())).isFalse();
    }

    // ── create_session ────────────────────────────────────────────────────────

    @Test
    void aSessionHoldsItsUserRoleTokenHashAndTimes() {
        UUID sid = session(store, "h0", false);

        Map<Object, Object> session = redis.opsForHash().entries(SessionStore.sessionKey(sid));
        assertThat(session).containsOnly(Map.entry("userId", user.toString()), Map.entry("role", "CUSTOMER"),
                Map.entry("refreshHash", "h0"), Map.entry("rememberMe", "0"),
                Map.entry("createdAt", String.valueOf(T.toEpochMilli())),
                Map.entry("lastActiveAt", String.valueOf(T.toEpochMilli())));
        assertThat(redis.opsForValue().get(SessionStore.tokenKey("h0"))).isEqualTo(sid.toString());
        assertThat(redis.opsForSet().members(SessionStore.userSessionsKey(user))).containsExactly(sid.toString());
        assertThat(redis.getExpire(SessionStore.sessionKey(sid))).isBetween(1795L, 1800L);
        assertThat(redis.getExpire(SessionStore.tokenKey("h0"))).isBetween(1795L, 1800L);
    }

    @Test
    void aNewSessionDropsTheUsersExpiredOnes() throws Exception {
        SessionStore quick = new SessionStore(redis, SHORT);
        session(quick, "old", false);
        Thread.sleep(2_300);

        UUID current = session(store, "new", false);

        assertThat(redis.opsForSet().members(SessionStore.userSessionsKey(user))).containsExactly(current.toString());
        assertThat(redis.getExpire(SessionStore.userSessionsKey(user))).isBetween(1795L, 1800L);
    }

    // ── rotate_refresh ────────────────────────────────────────────────────────

    @Test
    void aRefreshRotatesAndTheOldTokenNeverWorksOnceTheNewOneIsUsed() {   // AC-1
        UUID sid = session(store, "h0", false);

        Rotation first = store.rotate("h0", "h1", after(60), true);

        assertThat(first).isEqualTo(new Rotated(sid, user, false, T, 1800, false));
        assertThat(store.rotate("h1", "h2", after(120), true)).isInstanceOf(Rotated.class);
        assertThat(store.rotate("h0", "h3", after(125), true)).isEqualTo(new Reused(user));
        assertThat(store.rotate("h0", "h4", after(600), true)).isEqualTo(new Reused(user));
        assertThat(redis.opsForHash().get(SessionStore.sessionKey(sid), "refreshHash")).isEqualTo("h2");
    }

    @Test
    void anOldTokenRotatedMoreThan30SecondsAgoIsReuse() {   // AC-2
        session(store, "h0", false);
        store.rotate("h0", "h1", after(0), true);

        assertThat(store.rotate("h0", "h2", after(31), true)).isEqualTo(new Reused(user));
        assertThat(store.rotate("h1", "h3", after(32), true)).as("the reuse changed nothing")
                .isInstanceOf(Rotated.class);
    }

    @Test
    void anUnknownTokenHasNoSession() {
        assertThat(store.rotate("nobody", "h1", T, true)).isEqualTo(new Expired());
        assertThat(redis.hasKey(SessionStore.tokenKey("h1"))).isFalse();
    }

    @Test
    void aLostAnswerMayBeRepeatedOnceWithin30SecondsAndTheSessionGoesOn() {   // AC-10
        UUID sid = session(store, "h0", false);
        store.rotate("h0", "h1", after(0), true);   // its answer is lost

        Rotation repeat = store.rotate("h0", "h2", after(10), true);

        assertThat(repeat).isEqualTo(new Rotated(sid, user, false, T, 1800, true));
        assertThat(store.rotate("h2", "h3", after(70), true)).isEqualTo(new Rotated(sid, user, false, T, 1800, false));
    }

    @Test
    void anOldTokenWhoseReplacementWasUsedIsReuseEvenWithin30Seconds() {   // AC-11
        session(store, "h0", false);
        store.rotate("h0", "h1", after(0), true);
        store.rotate("h1", "h2", after(5), true);

        assertThat(store.rotate("h0", "h3", after(10), true)).isEqualTo(new Reused(user));
    }

    @Test
    void aThirdTryOfTheSameTokenIsReuse() {   // AC-12
        session(store, "h0", false);
        store.rotate("h0", "h1", after(0), true);
        store.rotate("h0", "h2", after(5), true);

        assertThat(store.rotate("h0", "h3", after(6), true)).isEqualTo(new Reused(user));
    }

    @Test
    void aReplacementCancelledByARepeatIsReuse() {   // AC-13
        session(store, "h0", false);
        store.rotate("h0", "h1", after(0), true);
        store.rotate("h0", "h2", after(5), true);   // cancels h1

        assertThat(store.rotate("h1", "h3", after(6), true)).isEqualTo(new Reused(user));
        assertThat(redis.hasKey(SessionStore.tokenKey("h1"))).isFalse();
    }

    @Test
    void twoParallelRefreshesAreBothAnsweredAndExactlyOneNewTokenWorks() throws Exception {   // AC-8
        session(store, "h0", false);
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Rotation>> both = new ArrayList<>();
        for (String next : List.of("hA", "hB")) {
            both.add(CompletableFuture.supplyAsync(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return store.rotate("h0", next, after(1), true);
            }));
        }
        go.countDown();

        assertThat(both).allSatisfy(f -> assertThat(f.join()).isInstanceOf(Rotated.class));
        List<Rotation> next = List.of(store.rotate("hA", "hA2", after(2), true),
                store.rotate("hB", "hB2", after(2), true));
        assertThat(next).filteredOn(Rotated.class::isInstance).hasSize(1);
        assertThat(next).filteredOn(Reused.class::isInstance).hasSize(1);
    }

    @Test
    void anIdleSessionEndsWhenItsLifeIsOver() throws Exception {   // AC-3, scaled: 2 s instead of 30 min
        SessionStore quick = new SessionStore(redis, SHORT);
        session(quick, "h0", false);

        Thread.sleep(2_300);

        assertThat(quick.rotate("h0", "h1", Instant.now(), false)).isEqualTo(new Expired());
    }

    @Test
    void aRefreshWithoutActivityDoesNotExtendTheSession() throws Exception {
        SessionStore quick = new SessionStore(redis, SHORT);
        session(quick, "h0", false);
        Thread.sleep(1_200);

        Rotation rotated = quick.rotate("h0", "h1", Instant.now(), false);

        assertThat(rotated).isInstanceOf(Rotated.class);
        assertThat(((Rotated) rotated).ttlSec()).isEqualTo(1);   // what was left, about 0.8 s
        Thread.sleep(1_100);
        assertThat(quick.rotate("h1", "h2", Instant.now(), false)).isEqualTo(new Expired());
    }

    @Test
    void activeRefreshesKeepASessionAliveFarBeyondItsIdleLife() throws Exception {   // AC-4, scaled: 6 s on 2 s
        SessionStore quick = new SessionStore(redis, SHORT);
        session(quick, "t0", false);

        for (int i = 0; i < 12; i++) {
            Thread.sleep(500);
            assertThat(quick.rotate("t" + i, "t" + (i + 1), Instant.now(), true)).as("refresh %d", i)
                    .isInstanceOf(Rotated.class);
        }
    }

    @Test
    void aRememberMeSessionGetsItsWholeLifeOnEveryRefresh() {
        UUID sid = session(store, "h0", true);

        assertThat(store.rotate("h0", "h1", after(60), false))
                .isEqualTo(new Rotated(sid, user, true, T, 2_592_000, false));
        assertThat(redis.getExpire(SessionStore.sessionKey(sid))).isBetween(2_591_990L, 2_592_000L);
    }

    // ── end_sessions ──────────────────────────────────────────────────────────

    @Test
    void endingAllSessionsKillsEveryWorkingToken() {
        session(store, "a0", false);
        session(store, "b0", true);
        store.rotate("b0", "b1", after(1), true);

        assertThat(store.endAll(user)).isEqualTo(2);

        assertThat(store.rotate("a0", "a1", after(2), true)).isEqualTo(new Expired());
        assertThat(store.rotate("b1", "b2", after(2), true)).isEqualTo(new Expired());
        assertThat(store.rotate("b0", "b3", after(3), true)).as("a used token stays reuse").isEqualTo(new Reused(user));
        assertThat(redis.keys("session:*")).isEmpty();
        assertThat(redis.hasKey(SessionStore.userSessionsKey(user))).isFalse();
        assertThat(store.endAll(user)).as("nothing left to end").isZero();
    }

    @Test
    void endingAllButOneKeepsTheSessionOfThatToken() {
        UUID kept = session(store, "keep", false);
        session(store, "other", false);

        assertThat(store.endAllExcept(user, "keep")).isEqualTo(1);

        assertThat(redis.opsForSet().members(SessionStore.userSessionsKey(user))).containsExactly(kept.toString());
        assertThat(store.rotate("keep", "keep2", after(1), true)).isInstanceOf(Rotated.class);
        assertThat(store.rotate("other", "other2", after(1), true)).isEqualTo(new Expired());
    }

    @Test
    void endingOneSessionByItsTokenLeavesTheOthers() {
        session(store, "mine", false);
        UUID other = session(store, "other", false);

        assertThat(store.endOne("mine")).isEqualTo(1);
        assertThat(store.endOne("mine")).as("already ended").isZero();

        assertThat(store.rotate("mine", "x", after(1), true)).isEqualTo(new Expired());
        assertThat(redis.opsForSet().members(SessionStore.userSessionsKey(user))).containsExactly(other.toString());
    }

    // ── TOKEN_OF: logout (ACC-07) ─────────────────────────────────────────────

    @Test
    void endingOneOfTheUsersOwnSessionsByItsTokenLeavesTheOthers() {
        session(store, "mine", false);
        UUID other = session(store, "other", false);

        assertThat(store.endOneOf("mine", user)).isEqualTo(1);
        assertThat(store.endOneOf("mine", user)).as("already ended").isZero();

        assertThat(store.rotate("mine", "x", after(1), true)).isEqualTo(new Expired());
        assertThat(redis.opsForSet().members(SessionStore.userSessionsKey(user))).containsExactly(other.toString());
        assertThat(store.rotate("other", "other2", after(1), true)).isInstanceOf(Rotated.class);
    }

    @Test
    void anotherUsersTokenEndsNothing_notEvenItsTokenKey() {
        UUID sid = session(store, "mine", false);

        assertThat(store.endOneOf("mine", UUID.randomUUID())).isZero();

        assertThat(redis.hasKey(SessionStore.sessionKey(sid))).isTrue();
        assertThat(redis.hasKey(SessionStore.tokenKey("mine"))).isTrue();
        assertThat(store.rotate("mine", "mine2", after(1), true)).isInstanceOf(Rotated.class);
    }

    @Test
    void anUnknownOrUsedTokenEndsNothing() {
        session(store, "first", false);
        assertThat(store.rotate("first", "second", after(1), true)).isInstanceOf(Rotated.class);

        assertThat(store.endOneOf("never-issued", user)).isZero();
        assertThat(store.endOneOf("first", user)).as("used: no longer the session's token").isZero();
        assertThat(store.rotate("second", "third", after(2), true)).isInstanceOf(Rotated.class);
    }

    @Test
    void aTokenKeyWhoseSessionIsGoneEndsNothing() {
        UUID sid = session(store, "mine", false);
        redis.delete(SessionStore.sessionKey(sid));   // its TTL ran out first

        assertThat(store.endOneOf("mine", user)).isZero();
    }

    @Test
    void redisNeverHoldsATokenOnlyItsHash() {
        RefreshTokens tokens = new RefreshTokens();
        String token = tokens.newToken();
        String next = tokens.newToken();
        session(store, RefreshTokens.hash(token), false);
        store.rotate(RefreshTokens.hash(token), RefreshTokens.hash(next), after(1), true);

        Set<String> keys = redis.keys("*");
        assertThat(keys).isNotEmpty().noneMatch(k -> k.contains(token) || k.contains(next));
        for (String key : keys) {
            String value = switch (redis.type(key).code()) {
                case "string" -> redis.opsForValue().get(key);
                case "hash" -> redis.opsForHash().entries(key).toString();
                default -> String.valueOf(redis.opsForSet().members(key));
            };
            assertThat(value).doesNotContain(token).doesNotContain(next);
        }
    }
}
