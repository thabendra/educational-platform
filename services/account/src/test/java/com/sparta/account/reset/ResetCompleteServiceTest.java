package com.sparta.account.reset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.account.jwt.IssuedToken;
import com.sparta.account.jwt.Role;
import com.sparta.account.password.PasswordHasher;
import com.sparta.account.reset.ResetStore.Taken;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.session.Tokens;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.signup.TestSignupSettings;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.outbox.Outbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * ResetCompleteService with its parts mocked: the failures the API test can't make on demand. The database fails →
 * the token is put back; Account Redis fails after the commit → the error goes on (503) with an ERROR log.
 */
@ExtendWith(OutputCaptureExtension.class)
class ResetCompleteServiceTest {

    static final Instant NOW = Instant.parse("2026-12-29T10:00:00.123456Z");
    static final String NEW = "Newpass34";

    final ResetStore store = mock(ResetStore.class);
    final UserRepository users = mock(UserRepository.class);
    final PasswordHasher passwords = mock(PasswordHasher.class);
    final SessionService sessions = mock(SessionService.class);
    final Outbox outbox = mock(Outbox.class);
    final TransactionTemplate transaction = mock(TransactionTemplate.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final String token = new RefreshTokens().newToken();
    final String tokenHash = RefreshTokens.hash(token);
    final UUID resetId = Ids.newId();
    final User user = mock(User.class);
    ResetCompleteService service;
    Taken taken;

    @BeforeEach
    void setUp() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", Clock.fixed(NOW, ZoneOffset.UTC));
        service = new ResetCompleteService(store, users, passwords, new SignupRules(TestSignupSettings.defaults()),
                sessions, outbox, transaction, meters, beans.getBeanProvider(Clock.class));
        UUID userId = Ids.newId();
        when(user.getId()).thenReturn(userId);
        when(user.getEmail()).thenReturn("mia@example.test");
        when(user.getRole()).thenReturn(Role.CUSTOMER);
        when(user.getStatus()).thenReturn(UserStatus.ACTIVE);
        when(user.getPasswordHash()).thenReturn("$argon2id$old");
        when(user.getFirstName()).thenReturn("Mia");
        when(users.findById(userId)).thenReturn(Optional.of(user));
        when(passwords.hash(NEW)).thenReturn("$argon2id$new");
        taken = new Taken(userId, resetId, NOW.plusSeconds(500));
        when(store.take(tokenHash)).thenReturn(Optional.of(taken));
        doAnswer(call -> {
            call.<Consumer<TransactionStatus>>getArgument(0).accept(mock(TransactionStatus.class));
            return null;
        }).when(transaction).executeWithoutResult(any());
    }

    @Test
    void theDatabaseDownPutsTheTokenBackAndTheErrorGoesOn() {
        when(users.changePassword(any(), anyString(), any())).thenThrow(new DataAccessResourceFailureException("down"));

        Throwable e = catchThrowable(this::complete);

        assertThat(e).isInstanceOf(DataAccessResourceFailureException.class);   // 503 by the error handler
        verify(store).restore(tokenHash, taken);
        verify(store, never()).end(anyString(), any());
        verify(sessions, never()).endAll(any());
    }

    @Test
    void aFailedRestoreIsKeptWithTheDatabaseError() {
        when(users.changePassword(any(), anyString(), any())).thenThrow(new DataAccessResourceFailureException("down"));
        when(store.restore(tokenHash, taken)).thenThrow(new RedisConnectionFailureException("also down"));

        Throwable e = catchThrowable(this::complete);

        assertThat(e).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(e.getSuppressed()).singleElement().isInstanceOf(RedisConnectionFailureException.class);
    }

    @Test
    void redisDownAfterTheCommitGoesOnAs503WithAnErrorLog(CapturedOutput output) {
        when(users.changePassword(any(), anyString(), any())).thenReturn(Optional.of(4L));
        UUID userId = user.getId();
        doThrow(new RedisConnectionFailureException("down")).when(sessions).endAll(userId);

        Throwable e = catchThrowable(this::complete);

        assertThat(e).isInstanceOf(RedisConnectionFailureException.class);
        verify(store, never()).restore(anyString(), any());   // the password is changed: no second try
        verify(outbox).add(eq(ResetCompleteService.EMAIL), eq(ResetCompleteService.EMAIL_TYPE), eq(1),
                eq(userId), eq(4L), any());
        assertThat(output.getAll()).containsPattern("ERROR.*password.reset_incomplete");
        assertThat(meters.find(ResetCompleteService.METRIC).tag("result", "unavailable").counter().count())
                .isEqualTo(1);
    }

    @Test
    void thePasswordChangeTimeIsInWholeMillisecondsOfTheAppsClock() {   // decision D44 a
        when(users.changePassword(any(), anyString(), any())).thenReturn(Optional.of(1L));
        when(sessions.create(user.getId(), Role.CUSTOMER, false))
                .thenReturn(new Tokens(new IssuedToken("access", 900), "refresh", 1800));

        assertThat(service.complete(resetId.toString(), token, NEW, NEW).refreshToken()).isEqualTo("refresh");

        verify(users).changePassword(user.getId(), "$argon2id$new", Instant.parse("2026-12-29T10:00:00.123Z"));
        verify(store).end("mia@example.test", resetId);
        verify(sessions).endAll(user.getId());
    }

    @Test
    void anAccountSuspendedBetweenTheReadAndTheUpdateIs403() {
        User suspended = mock(User.class);
        when(suspended.getStatus()).thenReturn(UserStatus.SUSPENDED);
        when(users.findById(user.getId())).thenReturn(Optional.of(user)).thenReturn(Optional.of(suspended));
        when(users.changePassword(any(), anyString(), any())).thenReturn(Optional.empty());

        Throwable e = catchThrowable(this::complete);

        assertThat(((SpartaException) e).code()).isEqualTo(ErrorCode.ACCOUNT_SUSPENDED);
        verify(outbox, never()).add(anyString(), anyString(), eq(1), any(), anyLong(), any());
        verify(store, never()).restore(anyString(), any());
    }

    @Test
    void theEmailGreetsByTheFirstNameTheChannelNameOrNothing() {
        User vendor = mock(User.class);
        when(vendor.getVendorName()).thenReturn("Blue Films");
        assertThat(ResetCompleteService.nameOf(user)).isEqualTo("Mia");
        assertThat(ResetCompleteService.nameOf(vendor)).isEqualTo("Blue Films");
        assertThat(ResetCompleteService.nameOf(mock(User.class))).isEmpty();
    }

    @Test
    void theEmailRowNeverPrintsTheAddress() {
        assertThat(new ResetCompleteService.PasswordChangedEmail("mia@example.test",
                new ResetCompleteService.TemplateData("Mia")).toString()).doesNotContain("mia@example.test");
    }

    private void complete() {
        service.complete(resetId.toString(), token, NEW, NEW);
    }
}
