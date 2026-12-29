package com.sparta.account.password;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.RedisConnectionFailureException;

import com.sparta.account.grpc.Callers.Caller;
import com.sparta.account.jwt.Role;
import com.sparta.account.login.LoginStore;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.signup.TestSignupSettings;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.account.video.ActiveUploads;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * PasswordChangeService with its parts mocked: what the API test can't make on demand. Account Redis down after the
 * commit → the error goes on (UNAVAILABLE) with an ERROR log; an account suspended between the read and the save →
 * UNAUTHENTICATED with nothing after it.
 */
@ExtendWith(OutputCaptureExtension.class)
class PasswordChangeServiceTest {

    static final String CURRENT = "Secret12";
    static final String NEW = "Newpass34";

    final UserRepository users = mock(UserRepository.class);
    final PasswordHasher passwords = mock(PasswordHasher.class);
    final LoginStore logins = mock(LoginStore.class);
    final ActiveUploads uploads = mock(ActiveUploads.class);
    final SessionService sessions = mock(SessionService.class);
    final PasswordChanger changer = mock(PasswordChanger.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final User user = mock(User.class);
    final UUID userId = Ids.newId();
    final String refreshToken = new RefreshTokens().newToken();
    PasswordChangeService service;

    @BeforeEach
    void setUp() {
        service = new PasswordChangeService(users, passwords, new SignupRules(TestSignupSettings.defaults()), logins,
                uploads, sessions, changer, TestSignupSettings.defaults(), meters);
        when(user.getId()).thenReturn(userId);
        when(user.getEmail()).thenReturn("mia@example.test");
        when(user.getRole()).thenReturn(Role.CUSTOMER);
        when(user.getStatus()).thenReturn(UserStatus.ACTIVE);
        when(user.getPasswordHash()).thenReturn("$argon2id$old");
        when(users.findById(userId)).thenReturn(Optional.of(user));
        when(logins.lockedFor("mia@example.test")).thenReturn(OptionalLong.empty());
        when(passwords.matches(CURRENT, "$argon2id$old")).thenReturn(true);
    }

    @Test
    void redisDownAfterTheCommitGoesOnWithAnErrorLog(CapturedOutput output) {
        when(changer.save(user, NEW)).thenReturn(Optional.of(Instant.parse("2026-12-29T10:00:00Z")));
        doThrow(new RedisConnectionFailureException("down")).when(logins).loginOk("mia@example.test");

        Throwable e = catchThrowable(this::change);

        assertThat(e).isInstanceOf(RedisConnectionFailureException.class);   // UNAVAILABLE by the error handler
        assertThat(output.getAll()).containsPattern("ERROR.*password.change_incomplete");
        assertThat(meters.find(PasswordChangeService.METRIC).tag("result", "unavailable").counter().count())
                .isEqualTo(1);
    }

    @Test
    void anAccountSuspendedBeforeTheSaveIsUnauthenticatedAndEndsNothing() {
        when(changer.save(user, NEW)).thenReturn(Optional.empty());

        Throwable e = catchThrowable(this::change);

        assertThat(((SpartaException) e).code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        verify(logins, never()).loginOk(any());
        verify(changer, never()).newSession(any(), anyBoolean());
    }

    @Test
    void aVendorOrSuperAdminNeverAsksForRememberMe() {
        when(user.getRole()).thenReturn(Role.VENDOR);
        when(changer.save(user, NEW)).thenReturn(Optional.of(Instant.parse("2026-12-29T10:00:00Z")));

        change();

        verify(sessions, never()).rememberMeOf(any(), any());
        verify(changer).newSession(user, false);
    }

    private void change() {
        service.change(new Caller(userId, Role.CUSTOMER), CURRENT, NEW, NEW, refreshToken);
    }
}
