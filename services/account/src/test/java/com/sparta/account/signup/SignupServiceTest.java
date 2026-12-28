package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import com.sparta.account.password.PasswordHasher;
import com.sparta.account.user.UserRepository;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** The main flow and every way out of it: what is checked, what is kept, and that a failure lets the hold go. */
class SignupServiceTest {

    final UserRepository users = mock(UserRepository.class);
    final SignupStore store = mock(SignupStore.class);
    final CodeEmail email = mock(CodeEmail.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    SignupService service;

    @BeforeEach
    void setUp() {
        AccountSignupProperties settings = TestSignupSettings.defaults();
        service = new SignupService(new SignupRules(settings), users, new PasswordHasher(settings), store,
                new SignupCodes(settings), email, settings, meters);
        when(store.holdUsername(anyString(), anyString(), any())).thenReturn(true);
        when(store.sendCode(any(), anyString())).thenReturn(new SendResult.Sent(1));
        when(email.send(anyString(), anyString())).thenReturn(Optional.empty());
    }

    @Test
    void ac1_aValidSignupIsStoredEmailedAndAnswered() {
        CodeSent reply = service.start(request("tom@example.test", "tom_k"));

        assertThat(reply.signupId()).isNotNull();
        assertThat(reply.emailMasked()).isEqualTo("t****@example.test");
        assertThat(reply.codeExpiresInSec()).isEqualTo(600);
        assertThat(reply.resendAfterSec()).isEqualTo(60);
        assertThat(reply.resendsLeft()).isEqualTo(5);
        assertThat(count("ok")).isEqualTo(1);

        InOrder order = inOrder(users, store, email);
        order.verify(users).emailTaken("tom@example.test");
        order.verify(users).usernameTaken("tom_k");
        order.verify(store).holdUsername("tom_k", "tom@example.test", reply.signupId());
        order.verify(store).sendCode(any(), anyString());
        order.verify(email).send(eq("tom@example.test"), anyString());
        verify(store, never()).releaseUsername(anyString(), any());
        verify(store, never()).undoSend(any(), anyString());
    }

    @Test
    void theEmailedCodeIsTheOneWhoseHashIsStoredAndThePasswordIsHashed() {
        CodeSent reply = service.start(request("tom@example.test", "tom_k"));

        ArgumentCaptor<PendingSignup> pending = ArgumentCaptor.forClass(PendingSignup.class);
        ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
        verify(store).sendCode(pending.capture(), hash.capture());
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(email).send(eq("tom@example.test"), code.capture());

        assertThat(code.getValue()).matches("[0-9]{6}");
        assertThat(hash.getValue()).isEqualTo(SignupCodes.hash(reply.signupId(), code.getValue()));
        assertThat(pending.getValue().signupId()).isEqualTo(reply.signupId());
        assertThat(pending.getValue().passwordHash()).startsWith("$argon2id$").doesNotContain("Secret12");
        assertThat(pending.getValue().firstName()).isEqualTo("Tom");
    }

    @Test
    void ac4_aBadFieldTouchesNothing() {
        SpartaException e = refusal(new SignupRequest("Tom", "Kim", "tom_k", "tom@example.test", "abc12345",
                "abc12345"));

        assertThat(e.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(e.field()).isEqualTo("password");
        verifyNoInteractions(users, store, email);
    }

    @Test
    void ac3_aRegisteredEmailIs409AndNoEmail() {
        when(users.emailTaken("tom@example.test")).thenReturn(true);

        SpartaException e = refusal(request("tom@example.test", "tom_k"));

        assertThat(e.code()).isEqualTo(ErrorCode.EMAIL_ALREADY_REGISTERED);
        assertThat(e.field()).isEqualTo("email");
        verifyNoInteractions(store, email);
        assertThat(count("email_taken")).isEqualTo(1);
    }

    @Test
    void ac2_anAccountsUsernameIs409AndNoEmail() {
        when(users.usernameTaken("John_1")).thenReturn(true);

        SpartaException e = refusal(request("tom@example.test", "John_1"));

        assertThat(e.code()).isEqualTo(ErrorCode.USERNAME_TAKEN);
        assertThat(e.field()).isEqualTo("username");
        verifyNoInteractions(store, email);
        assertThat(count("username_taken")).isEqualTo(1);
    }

    @Test
    void aUsernameHeldByAnotherSignupIs409AndNothingIsSent() {
        when(store.holdUsername(anyString(), anyString(), any())).thenReturn(false);

        SpartaException e = refusal(request("tom@example.test", "tom_k"));

        assertThat(e.code()).isEqualTo(ErrorCode.USERNAME_TAKEN);
        verify(store, never()).sendCode(any(), anyString());
        verify(store, never()).releaseUsername(anyString(), any());   // not ours to release
        verifyNoInteractions(email);
    }

    @Test
    void ac6_theCooldownIs429WithTheTimeLeftAndLetsTheHoldGo() {
        when(store.sendCode(any(), anyString())).thenReturn(new SendResult.TooSoon(30));

        SpartaException e = refusal(request("tom@example.test", "tom_k"));

        assertThat(e.code()).isEqualTo(ErrorCode.RESEND_TOO_SOON);
        assertThat(e.details()).containsEntry("retryAfterSec", 30);
        verify(store).releaseUsername(eq("tom_k"), any());
        verifyNoInteractions(email);
        assertThat(count("limited")).isEqualTo(1);
    }

    @Test
    void theHourlyLimitIs429CodeLimitAndLetsTheHoldGo() {
        when(store.sendCode(any(), anyString())).thenReturn(new SendResult.Limit(1800));

        SpartaException e = refusal(request("tom@example.test", "tom_k"));

        assertThat(e.code()).isEqualTo(ErrorCode.CODE_LIMIT);
        assertThat(e.details()).containsEntry("retryAfterSec", 1800);
        verify(store).releaseUsername(eq("tom_k"), any());
        verifyNoInteractions(email);
    }

    @Test
    void ac5_aFailedEmailIsUndoneReleasedAnd503() {
        when(email.send(anyString(), anyString())).thenReturn(Optional.of("SES 503 ServiceUnavailable"));

        SpartaException e = refusal(request("tom@example.test", "tom_k"));

        assertThat(e.code()).isEqualTo(ErrorCode.EMAIL_UNAVAILABLE);
        ArgumentCaptor<UUID> undone = ArgumentCaptor.forClass(UUID.class);
        verify(store).undoSend(undone.capture(), eq("tom@example.test"));
        verify(store).releaseUsername("tom_k", undone.getValue());
        assertThat(count("email_down")).isEqualTo(1);
    }

    @Test
    void aRedisFailureDuringTheSendStillLetsTheHoldGo() {
        when(store.sendCode(any(), anyString())).thenThrow(new IllegalStateException("Redis timed out"));

        catchThrowableOfType(IllegalStateException.class, () -> service.start(request("tom@example.test", "tom_k")));

        verify(store).releaseUsername(eq("tom_k"), any());
        verifyNoInteractions(email);
    }

    @Test
    void theLogsDomainIsTheAddressesLastPartInLowerCase() {
        assertThat(SignupService.domainOf("Tom@Mail.Example.TEST")).isEqualTo("mail.example.test");
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static SignupRequest request(String email, String username) {
        return new SignupRequest("Tom", "Kim", username, email, "Secret12", "Secret12");
    }

    private SpartaException refusal(SignupRequest request) {
        SpartaException e = catchThrowableOfType(SpartaException.class, () -> service.start(request));
        assertThat(e).as("refused").isNotNull();
        return e;
    }

    private double count(String result) {
        var counter = meters.find(SignupService.METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }
}
