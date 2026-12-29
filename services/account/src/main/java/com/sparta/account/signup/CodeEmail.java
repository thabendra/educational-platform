package com.sparta.account.signup;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.ses.model.SendEmailRequest;

/**
 * Sends an email through SES, right away: the sign-up code (ACC-03 step 8), the password reset code (ACC-08, decision
 * D38 a) or a set-password link ({@link #sendInvite}, ACC-15, decision D59 a), each a plain text email of its own, no
 * template. One SES, so one retry policy and one breaker for all. (The invite link never goes through the outbox: its
 * token would wait there in plain text, and the Super Admin must know at once that the email failed.)
 *
 * <ul>
 *   <li>About 3 s in all (resilience: "about 3 s with one retry"): at most {@value #TRIES} tries of
 *       {@link #TRY_TIMEOUT} each, {@link #PAUSE} apart. Only a failure a second try can cure is retried: a
 *       timeout, a lost connection, SES 5xx or throttling. A refusal (MessageRejected, 4xx) is not.</li>
 *   <li>A circuit breaker with the §5.9 defaults of every other client: after {@value #BREAKER_IN_A_ROW} failures
 *       of SES in a row it stays open {@link #BREAKER_OPEN}, and no call is made then.</li>
 *   <li>The address, the code and the link are private: a failure keeps only SES's error code or the exception's class, never
 *       a message (SES's messages can quote the address). {@code ses_send_seconds} times each send.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class CodeEmail {

    /** The setting with the verified sender address (SPARTA_EMAIL_FROM), also used by the outbox's emails. */
    static final String FROM_SETTING = "sparta.email.from";

    static final int TRIES = 2;
    static final Duration TRY_TIMEOUT = Duration.ofMillis(1400);
    static final Duration PAUSE = Duration.ofMillis(200);
    static final int BREAKER_IN_A_ROW = 5;
    static final Duration BREAKER_OPEN = Duration.ofSeconds(30);

    static final String SUBJECT = "Your SPARTA sign-up code";
    static final String RESET_SUBJECT = "Your SPARTA password reset code";
    static final String INVITE_SUBJECT = "Set your SPARTA password";

    /** Which code an email carries: its subject and its text. */
    public enum Kind {
        SIGNUP, RESET
    }

    private final SesClient ses;
    private final String from;
    private final int validMinutes;
    private final CircuitBreaker breaker;
    private final Timer timer;

    public CodeEmail(SesClient ses, Environment environment, AccountSignupProperties settings, MeterRegistry meters) {
        this.ses = ses;
        this.from = environment.getProperty(FROM_SETTING);
        if (from == null || from.isBlank()) {
            throw new IllegalArgumentException("missing setting " + FROM_SETTING + " (SPARTA_EMAIL_FROM): the "
                    + "verified SES sender of the code emails");
        }
        this.validMinutes = Math.max(1, settings.code().ttlSec() / 60);
        // The last n calls all failed = n failures in a row (as GrpcClients does it).
        this.breaker = CircuitBreaker.of("account->ses", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(BREAKER_IN_A_ROW)
                .minimumNumberOfCalls(BREAKER_IN_A_ROW)
                .failureRateThreshold(100)
                .waitDurationInOpenState(BREAKER_OPEN)
                .permittedNumberOfCallsInHalfOpenState(1)
                .build());
        this.timer = Timer.builder("ses.send").description("Sending one code email through SES, retry included")
                .publishPercentileHistogram().register(meters);
    }

    /** Sends the sign-up code to the address: {@link #send(Kind, String, String)} with {@link Kind#SIGNUP}. */
    public Optional<String> send(String to, String code) {
        return send(Kind.SIGNUP, to, code);
    }

    /** Sends the code to the address. Empty when SES took it; otherwise why not (never the address or the code). */
    public Optional<String> send(Kind kind, String to, String code) {
        boolean reset = kind == Kind.RESET;
        return deliver(to, reset ? RESET_SUBJECT : SUBJECT, reset ? resetText(code) : text(code));
    }

    /**
     * Sends a set-password link (ACC-15, ACC-21). Empty when SES took it; otherwise why not (never the address or the
     * link).
     *
     * @param channel    the vendor's channel name, or null (the Super Admin's own link)
     * @param link       the page with the token in its fragment
     * @param validHours account.vendor-invite.ttl-hours
     */
    public Optional<String> sendInvite(String to, String channel, String link, int validHours) {
        return deliver(to, INVITE_SUBJECT, inviteText(channel, link, validHours));
    }

    private Optional<String> deliver(String to, String subject, String body) {
        if (!breaker.tryAcquirePermission()) {
            return Optional.of(CallNotPermittedException.class.getSimpleName());
        }
        long start = System.nanoTime();
        Optional<String> failure = Optional.empty();
        boolean sesDown = false;
        try {
            for (int attempt = 1; attempt <= TRIES; attempt++) {
                Problem problem = tryOnce(to, subject, body);
                if (problem == null) {
                    failure = Optional.empty();
                    sesDown = false;
                    break;
                }
                failure = Optional.of(problem.reason());
                sesDown = problem.retryable();
                if (!problem.retryable() || attempt == TRIES) {
                    break;
                }
                pause();
            }
        } finally {
            long took = System.nanoTime() - start;
            timer.record(Duration.ofNanos(took));
            if (sesDown) {
                breaker.onError(took, TimeUnit.NANOSECONDS, new IllegalStateException("SES"));
            } else {
                breaker.onSuccess(took, TimeUnit.NANOSECONDS);   // SES answered
            }
        }
        return failure;
    }

    private record Problem(String reason, boolean retryable) {
    }

    private Problem tryOnce(String to, String subject, String body) {
        try {
            ses.sendEmail(SendEmailRequest.builder()
                    .source(from)
                    .destination(d -> d.toAddresses(to))
                    .message(m -> m.subject(s -> s.data(subject).charset("UTF-8"))
                            .body(b -> b.text(t -> t.data(body).charset("UTF-8"))))
                    .overrideConfiguration(o -> o.apiCallAttemptTimeout(TRY_TIMEOUT).apiCallTimeout(TRY_TIMEOUT))
                    .build());
            return null;
        } catch (AwsServiceException e) {
            String errorCode = e.awsErrorDetails() == null ? null : e.awsErrorDetails().errorCode();
            boolean retryable = e.statusCode() >= 500 || e.isThrottlingException();
            return new Problem("SES " + e.statusCode() + " " + (errorCode == null ? "error" : errorCode), retryable);
        } catch (SdkClientException e) {   // a timeout, a refused or lost connection: no address in these
            return new Problem(e.getClass().getSimpleName(), true);
        }
    }

    String text(String code) {
        return "Your SPARTA code is " + code + ".\n\n"
                + "It is valid for " + validMinutes + " minutes. Type it on the sign-up page to finish creating your "
                + "account.\n\n"
                + "If you didn't sign up for SPARTA, you can ignore this email.\n";
    }

    String resetText(String code) {
        return "Your SPARTA password reset code is " + code + ".\n\n"
                + "It is valid for " + validMinutes + " minutes. Type it on the reset page to choose a new "
                + "password.\n\n"
                + "If you didn't ask to reset your password, you can ignore this email: your password stays the "
                + "same.\n";
    }

    static String inviteText(String channel, String link, int validHours) {
        String what = channel == null ? "A SPARTA account has been created for you."
                : "A SPARTA channel has been created for you: " + channel + ".";
        return what + "\n\n"
                + "Open this link to set your password and log in:\n" + link + "\n\n"
                + "The link works once, for " + validHours + " hours. If it has expired, ask the SPARTA team for a new "
                + "one.\n\n"
                + "If you didn't expect this email, you can ignore it.\n";
    }

    private static void pause() {
        try {
            Thread.sleep(PAUSE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
