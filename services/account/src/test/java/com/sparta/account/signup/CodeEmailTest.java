package com.sparta.account.signup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.ses.model.SendEmailRequest;
import software.amazon.awssdk.services.ses.model.SendEmailResponse;

/** D1 a and D2 a: what is tried again, the time limits, the breaker, and that no failure quotes the address. */
class CodeEmailTest {

    static final String TO = "mia.private@example.test";

    final FakeSes ses = new FakeSes();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final CodeEmail email = new CodeEmail(ses, new MockEnvironment().withProperty("sparta.email.from",
            "no-reply@sparta.test"), TestSignupSettings.defaults(), meters);

    @Test
    void anAcceptedEmailIsOneCallWithTheCodeAndTheTimeLimits() {
        assertThat(email.send(TO, "481516")).isEmpty();

        assertThat(ses.requests).hasSize(1);
        SendEmailRequest request = ses.requests.get(0);
        assertThat(request.source()).isEqualTo("no-reply@sparta.test");
        assertThat(request.destination().toAddresses()).containsExactly(TO);
        assertThat(request.message().subject().data()).isEqualTo("Your SPARTA sign-up code").doesNotContain("481516");
        assertThat(request.message().body().text().data()).contains("481516").contains("valid for 10 minutes");
        assertThat(request.overrideConfiguration().orElseThrow().apiCallAttemptTimeout())
                .contains(Duration.ofMillis(1400));
        assertThat(meters.find("ses.send").timer().count()).isEqualTo(1);
    }

    @Test
    void aResetEmailHasItsOwnSubjectAndTextAndTheSameTimeLimits() {   // ACC-08, decision D38 a
        assertThat(email.send(CodeEmail.Kind.RESET, TO, "271828")).isEmpty();

        SendEmailRequest request = ses.requests.get(0);
        assertThat(request.destination().toAddresses()).containsExactly(TO);
        assertThat(request.message().subject().data()).isEqualTo("Your SPARTA password reset code");
        assertThat(request.message().body().text().data()).contains("password reset code is 271828.")
                .contains("valid for 10 minutes").contains("your password stays the same")
                .doesNotContain("sign-up");
        assertThat(request.overrideConfiguration().orElseThrow().apiCallAttemptTimeout())
                .contains(Duration.ofMillis(1400));
    }

    @Test
    void anInviteEmailHasTheLinkTheChannelTheHoursAndTheSameTimeLimits() {   // ACC-15, decision D59 a
        String link = "https://app.sparta.example/invite#token=abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ";

        assertThat(email.sendInvite(TO, "Code Club", link, 48)).isEmpty();

        SendEmailRequest request = ses.requests.get(0);
        assertThat(request.destination().toAddresses()).containsExactly(TO);
        assertThat(request.message().subject().data()).isEqualTo("Set your SPARTA password").doesNotContain(link);
        assertThat(request.message().body().text().data()).contains(link).contains("channel has been created for "
                + "you: Code Club.").contains("works once, for 48 hours").doesNotContain("code is");
        assertThat(request.overrideConfiguration().orElseThrow().apiCallAttemptTimeout())
                .contains(Duration.ofMillis(1400));
    }

    @Test
    void anInviteWithoutAChannelIsTheSuperAdminsOwn() {   // ACC-21 reuses it
        assertThat(CodeEmail.inviteText(null, "https://app.sparta.example/invite#token=x", 48))
                .startsWith("A SPARTA account has been created for you.").doesNotContain("channel");
    }

    @Test
    void anInviteIsTriedOnceMoreAndItsFailureNeverQuotesTheLink() {
        ses.answers(() -> {
            throw SdkClientException.create("connection refused");
        }, () -> {
            throw SdkClientException.create("connection refused");
        });

        String why = email.sendInvite(TO, "Code Club", "https://app.sparta.example/invite#token=secret", 48)
                .orElseThrow();

        assertThat(ses.requests).hasSize(2);
        assertThat(why).isEqualTo("SdkClientException").doesNotContain("secret").doesNotContain(TO);
    }

    @Test
    void theSignUpKindIsTheDefault() {
        email.send(CodeEmail.Kind.SIGNUP, TO, "111111");
        email.send(TO, "222222");

        assertThat(ses.requests).extracting(r -> r.message().subject().data())
                .containsOnly("Your SPARTA sign-up code");
    }

    @Test
    void aTimeoutIsTriedOnceMore() {
        ses.answers(() -> {
            throw ApiCallAttemptTimeoutException.builder().message("1400 ms").build();
        }, null);

        assertThat(email.send(TO, "1")).isEmpty();
        assertThat(ses.requests).hasSize(2);
    }

    @Test
    void twoTimeoutsAreAFailureNamedByItsKind() {
        ses.always(() -> {
            throw ApiCallAttemptTimeoutException.builder().message("timed out for " + TO).build();
        });

        assertThat(email.send(TO, "1")).contains("ApiCallAttemptTimeoutException");
        assertThat(ses.requests).hasSize(2);   // never a third
    }

    @Test
    void sesErrorsAndThrottlingAreTriedOnceMore() {
        ses.answers(() -> {
            throw ses(503, "ServiceUnavailable");
        }, null);
        assertThat(email.send(TO, "1")).isEmpty();

        ses.requests.clear();
        ses.answers(() -> {
            throw ses(400, "Throttling");
        }, null);
        assertThat(email.send(TO, "1")).isEmpty();
        assertThat(ses.requests).hasSize(2);
    }

    @Test
    void aRefusalIsNotTriedAgainAndKeepsOnlySesErrorCode() {
        ses.always(() -> {
            throw ses(400, "MessageRejected");
        });

        assertThat(email.send(TO, "1")).contains("SES 400 MessageRejected");
        assertThat(ses.requests).hasSize(1);
    }

    @Test
    void noFailureQuotesTheAddressOrTheCode() {
        ses.always(() -> {
            throw ses(400, "InvalidParameterValue");   // SES's own message names the address
        });

        assertThat(email.send(TO, "481516").orElseThrow()).doesNotContain(TO).doesNotContain("481516");
    }

    @Test
    void afterFiveFailedSendsInARowSesIsLeftAloneForAWhile() {
        ses.always(() -> {
            throw SdkClientException.create("connection refused");
        });
        for (int i = 0; i < CodeEmail.BREAKER_IN_A_ROW; i++) {
            assertThat(email.send(TO, "1")).isPresent();
        }
        int calls = ses.requests.size();

        assertThat(email.send(TO, "1")).contains("CallNotPermittedException");
        assertThat(ses.requests).hasSize(calls);   // the open breaker made no call
    }

    @Test
    void refusalsDoNotOpenTheBreaker() {   // SES answered, so it is up
        ses.always(() -> {
            throw ses(400, "MessageRejected");
        });
        for (int i = 0; i < CodeEmail.BREAKER_IN_A_ROW + 2; i++) {
            email.send(TO, "1");
        }

        assertThat(ses.requests).hasSize(CodeEmail.BREAKER_IN_A_ROW + 2);
    }

    @Test
    void theWholeSendStaysNearThreeSeconds() {
        assertThat(CodeEmail.TRY_TIMEOUT.multipliedBy(CodeEmail.TRIES).plus(CodeEmail.PAUSE))
                .isLessThanOrEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void withoutASenderAccountDoesNotStart() {
        assertThatThrownBy(() -> new CodeEmail(ses, new MockEnvironment(), TestSignupSettings.defaults(), meters))
                .hasMessageContaining("missing setting sparta.email.from (SPARTA_EMAIL_FROM)");
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static AwsServiceException ses(int status, String code) {
        return AwsServiceException.builder().statusCode(status).message("Email address is not valid: " + TO)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).errorMessage("about " + TO).build())
                .build();
    }

    /** An SES client that records each request and answers from a script. */
    static final class FakeSes implements SesClient {

        final List<SendEmailRequest> requests = new ArrayList<>();
        private final List<Supplier<SendEmailResponse>> script = new ArrayList<>();
        private Supplier<SendEmailResponse> otherwise = () -> SendEmailResponse.builder().messageId("m").build();

        /** One answer per call, in order; null means accepted. Later calls are accepted. */
        @SafeVarargs
        final void answers(Supplier<SendEmailResponse>... answers) {
            script.clear();
            for (Supplier<SendEmailResponse> answer : answers) {
                script.add(answer == null ? () -> SendEmailResponse.builder().messageId("m").build() : answer);
            }
        }

        void always(Supplier<SendEmailResponse> answer) {
            script.clear();
            otherwise = answer;
        }

        @Override
        public SendEmailResponse sendEmail(SendEmailRequest request) {
            requests.add(request);
            return (script.isEmpty() ? otherwise : script.remove(0)).get();
        }

        @Override
        public String serviceName() {
            return "ses";
        }

        @Override
        public void close() {
        }
    }
}
