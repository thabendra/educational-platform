package com.sparta.account.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import com.sparta.account.jwt.IssuedToken;
import com.sparta.account.jwt.Role;
import com.sparta.account.jwt.TokenIssuer;
import com.sparta.account.signup.TestRedis;
import com.sparta.account.user.UserStatus;
import com.sparta.account.user.UserStatusReader;
import com.sparta.account.user.UserStatusReader.StatusAndRole;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * SessionService (ACC-02) on the real scripts in a Testcontainers Redis; the users table and the token signer are
 * stand-ins. AC-5, AC-6, AC-7, reuse ending every session, the results counted, and what is logged.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class SessionServiceTest {

    @Container
    static GenericContainer<?> container = TestRedis.create();

    static StringRedisTemplate redis;

    final UUID user = UUID.randomUUID();
    final UserStatusReader users = mock(UserStatusReader.class);
    final TokenIssuer issuer = mock(TokenIssuer.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final MutableClock clock = new MutableClock();
    SessionService sessions;

    @BeforeAll
    static void connect() {
        redis = TestRedis.template(container);
    }

    @AfterAll
    static void disconnect() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @BeforeEach
    void setUp() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        when(issuer.issue(any(), any())).thenAnswer(call -> new IssuedToken(
                "access-for-" + call.getArgument(1), 60));
        sessions = new SessionService(new SessionStore(redis, SessionStoreTest.CATALOGUE), new RefreshTokens(),
                issuer, users, SessionStoreTest.CATALOGUE, meters, provider(clock));
        status(UserStatus.ACTIVE, Role.CUSTOMER);
    }

    void status(UserStatus status, Role role) {
        when(users.read(user)).thenReturn(Optional.of(new StatusAndRole(status, role)));
    }

    double counted(String result) {
        var counter = meters.find(SessionService.METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    static ErrorCode codeOf(Runnable call) {
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(call::run);
        assertThat(t).isInstanceOf(SpartaException.class);
        return ((SpartaException) t).code();
    }

    // ── create ────────────────────────────────────────────────────────────────

    @Test
    void aNewSessionGivesAnAccessTokenAndA43CharacterRefreshToken(CapturedOutput output) {
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);

        assertThat(tokens.access().token()).isEqualTo("access-for-CUSTOMER");
        assertThat(tokens.refreshToken()).hasSize(43);
        assertThat(tokens.refreshTokenExpiresInSec()).isEqualTo(1800);
        assertThat(sessions.create(user, Role.CUSTOMER, true).refreshTokenExpiresInSec()).isEqualTo(2_592_000);
        String created = output.getAll().lines().filter(l -> l.contains("session.created")).findFirst().orElseThrow();
        assertThat(created).contains(user.toString()).contains("CUSTOMER").contains("rememberMe");
        assertThat(output.getAll()).doesNotContain(tokens.refreshToken())
                .doesNotContain(RefreshTokens.hash(tokens.refreshToken()));
    }

    @Test
    void customersMayHaveManySessions() {   // FR-LI-07
        Tokens phone = sessions.create(user, Role.CUSTOMER, false);
        Tokens laptop = sessions.create(user, Role.CUSTOMER, false);

        assertThat(sessions.refresh(phone.refreshToken(), true)).isNotNull();
        assertThat(sessions.refresh(laptop.refreshToken(), true)).isNotNull();
    }

    @Test
    void aSuperAdminLoginEndsTheirOlderSession() {   // AC-7
        status(UserStatus.ACTIVE, Role.SUPER_ADMIN);
        Tokens deviceA = sessions.create(user, Role.SUPER_ADMIN, false);
        Tokens deviceB = sessions.create(user, Role.SUPER_ADMIN, false);

        assertThat(codeOf(() -> sessions.refresh(deviceA.refreshToken(), true))).isEqualTo(ErrorCode.SESSION_EXPIRED);
        assertThat(sessions.refresh(deviceB.refreshToken(), true).access().token()).isEqualTo("access-for-SUPER_ADMIN");
    }

    // ── refresh ───────────────────────────────────────────────────────────────

    @Test
    void aRefreshGivesNewTokensAndCountsOk() {   // AC-1
        Tokens first = sessions.create(user, Role.CUSTOMER, false);

        Tokens next = sessions.refresh(first.refreshToken(), true);

        assertThat(next.refreshToken()).hasSize(43).isNotEqualTo(first.refreshToken());
        assertThat(next.refreshTokenExpiresInSec()).isEqualTo(1800);
        assertThat(counted("ok")).isEqualTo(1);
    }

    @Test
    void reuseEndsEverySessionOfTheUserAndIsLogged(CapturedOutput output) {   // AC-2
        Tokens stolen = sessions.create(user, Role.CUSTOMER, false);
        Tokens other = sessions.create(user, Role.CUSTOMER, false);
        Tokens current = sessions.refresh(stolen.refreshToken(), true);
        clock.advance(31);

        assertThat(codeOf(() -> sessions.refresh(stolen.refreshToken(), true)))
                .isEqualTo(ErrorCode.REFRESH_TOKEN_REUSED);

        assertThat(codeOf(() -> sessions.refresh(current.refreshToken(), true))).isEqualTo(ErrorCode.SESSION_EXPIRED);
        assertThat(codeOf(() -> sessions.refresh(other.refreshToken(), true))).isEqualTo(ErrorCode.SESSION_EXPIRED);
        assertThat(counted("reused")).isEqualTo(1);
        String reuse = output.getAll().lines().filter(l -> l.contains("session.reuse")).findFirst().orElseThrow();
        assertThat(reuse).contains("WARN").contains(user.toString());
        assertThat(output.getAll()).doesNotContain(stolen.refreshToken())
                .doesNotContain(RefreshTokens.hash(stolen.refreshToken()));
    }

    @Test
    void aSuspendedUserGets403AndTheSessionIsGone() {   // AC-5
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        status(UserStatus.SUSPENDED, Role.CUSTOMER);

        assertThat(codeOf(() -> sessions.refresh(tokens.refreshToken(), true)))
                .isEqualTo(ErrorCode.ACCOUNT_SUSPENDED);

        assertThat(redis.keys("session:*")).isEmpty();
        assertThat(redis.keys("rt:*")).isEmpty();
        assertThat(counted("suspended")).isEqualTo(1);
    }

    // ── the password change backstop (ACC-10, FR-FP-06) ──────────────────────

    @Test
    void aSessionMadeBeforeThePasswordChangedEndsAtItsNextRefresh() {
        Tokens tokens = sessions.create(user, Role.CUSTOMER, true);   // Remember me too (ACC-10 AC-2)
        clock.advance(60);
        changedAt(clock.instant());

        assertThat(codeOf(() -> sessions.refresh(tokens.refreshToken(), true)))
                .isEqualTo(ErrorCode.SESSION_EXPIRED);

        assertThat(redis.keys("session:*")).isEmpty();
        assertThat(redis.keys("rt:*")).isEmpty();
        assertThat(counted("password_changed")).isEqualTo(1);
    }

    @Test
    void aSessionMadeAfterOrInTheSameMillisecondAsTheChangeGoesOn() {
        changedAt(clock.instant());   // the reset's own new session is made right after, on the same clock
        Tokens sameMoment = sessions.create(user, Role.CUSTOMER, false);
        clock.advance(1);
        Tokens later = sessions.create(user, Role.CUSTOMER, false);

        assertThat(sessions.refresh(sameMoment.refreshToken(), true).refreshToken()).hasSize(43);
        assertThat(sessions.refresh(later.refreshToken(), true).refreshToken()).hasSize(43);
        assertThat(counted("password_changed")).isZero();
    }

    @Test
    void aPasswordNeverChangedEndsNothing() {
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        clock.advance(60);
        when(users.read(user)).thenReturn(Optional.of(new StatusAndRole(UserStatus.ACTIVE, Role.CUSTOMER, null)));

        assertThat(sessions.refresh(tokens.refreshToken(), true).refreshToken()).hasSize(43);
    }

    void changedAt(Instant changed) {
        when(users.read(user)).thenReturn(Optional.of(new StatusAndRole(UserStatus.ACTIVE, Role.CUSTOMER, changed)));
    }

    @Test
    void aChangedRoleGoesIntoTheNewAccessToken() {   // AC-6
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        status(UserStatus.ACTIVE, Role.VENDOR);

        assertThat(sessions.refresh(tokens.refreshToken(), true).access().token()).isEqualTo("access-for-VENDOR");
    }

    @Test
    void aRemovedInvitedOrMissingUserLooksLikeAnEndedSession() {
        for (Optional<StatusAndRole> now : java.util.List.of(
                Optional.of(new StatusAndRole(UserStatus.REMOVED, Role.VENDOR)),
                Optional.of(new StatusAndRole(UserStatus.INVITED, Role.VENDOR)), Optional.<StatusAndRole>empty())) {
            when(users.read(user)).thenReturn(Optional.of(new StatusAndRole(UserStatus.ACTIVE, Role.VENDOR)));
            Tokens tokens = sessions.create(user, Role.VENDOR, false);
            when(users.read(user)).thenReturn(now);

            assertThat(codeOf(() -> sessions.refresh(tokens.refreshToken(), true))).as("%s", now)
                    .isEqualTo(ErrorCode.SESSION_EXPIRED);
            assertThat(redis.keys("session:*")).as("%s", now).isEmpty();
        }
        assertThat(counted("expired")).isEqualTo(3);
    }

    @Test
    void aRepeatedLostAnswerIsCountedAsRepeated() {   // AC-10
        Tokens first = sessions.create(user, Role.CUSTOMER, false);
        sessions.refresh(first.refreshToken(), true);   // its answer is lost
        clock.advance(10);

        Tokens again = sessions.refresh(first.refreshToken(), true);

        assertThat(again.refreshToken()).hasSize(43);
        assertThat(counted("repeated")).isEqualTo(1);
        assertThat(sessions.refresh(again.refreshToken(), true)).isNotNull();
    }

    @Test
    void anUnknownTokenIsAnEndedSession() {
        assertThat(codeOf(() -> sessions.refresh(new RefreshTokens().newToken(), true)))
                .isEqualTo(ErrorCode.SESSION_EXPIRED);
        assertThat(counted("expired")).isEqualTo(1);
    }

    @Test
    void aFailedUserReadLeavesTheOldTokenRepeatable() {   // the database down after the rotation: 503, then CR-17
        Tokens first = sessions.create(user, Role.CUSTOMER, false);
        when(users.read(user)).thenThrow(new org.springframework.dao.QueryTimeoutException("500 ms"))
                .thenReturn(Optional.of(new StatusAndRole(UserStatus.ACTIVE, Role.CUSTOMER)));
        assertThatThrownBy(() -> sessions.refresh(first.refreshToken(), true))
                .isInstanceOf(org.springframework.dao.QueryTimeoutException.class);

        clock.advance(5);
        assertThat(sessions.refresh(first.refreshToken(), true)).isNotNull();
        assertThat(counted("repeated")).isEqualTo(1);
    }

    // ── end ───────────────────────────────────────────────────────────────────

    @Test
    void endingOneAllOrAllButOne() {
        Tokens a = sessions.create(user, Role.CUSTOMER, false);
        Tokens b = sessions.create(user, Role.CUSTOMER, false);
        Tokens c = sessions.create(user, Role.CUSTOMER, false);

        assertThat(sessions.endOne(a.refreshToken(), UUID.randomUUID())).as("not that user's").isFalse();
        assertThat(sessions.endOne(a.refreshToken(), user)).isTrue();
        assertThat(sessions.endOne(a.refreshToken(), user)).as("already ended").isFalse();
        assertThat(codeOf(() -> sessions.refresh(a.refreshToken(), true))).isEqualTo(ErrorCode.SESSION_EXPIRED);

        sessions.endAllExcept(user, b.refreshToken());
        assertThat(codeOf(() -> sessions.refresh(c.refreshToken(), true))).isEqualTo(ErrorCode.SESSION_EXPIRED);
        Tokens b2 = sessions.refresh(b.refreshToken(), true);

        sessions.endAll(user);
        assertThat(codeOf(() -> sessions.refresh(b2.refreshToken(), true))).isEqualTo(ErrorCode.SESSION_EXPIRED);
        assertThat(redis.keys("session:*")).isEmpty();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /** A clock the test moves on: the repeat rule's 30 s use the service's time. */
    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-28T10:00:00Z");

        void advance(long seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }

    @SuppressWarnings("unchecked")
    static ObjectProvider<Clock> provider(Clock clock) {
        ObjectProvider<Clock> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable(any())).thenReturn(clock);
        return provider;
    }
}
