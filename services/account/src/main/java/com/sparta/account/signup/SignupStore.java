package com.sparta.account.signup;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * The pending sign-ups in Account Redis (ACC-03, §8.6), through the Lua scripts in resources/redis: each is one
 * atomic step. Keys put the shared part in braces (signup_email:{mia@example.test}), the hash tag of §6.2; emails
 * and usernames are in lower case there. Nothing here logs a key: they hold emails.
 *
 * <p>A Redis that is down or slower than service.redis-command-timeout-ms throws, and the error handler answers
 * 503 SERVICE_UNAVAILABLE (nothing is saved then).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SignupStore {

    /** code_count:{email} counts the codes of one hour (FR-SU-14). */
    static final Duration COUNT_WINDOW = Duration.ofHours(1);

    @SuppressWarnings("rawtypes")   // a Lua table comes back as a List of Long and String
    private static final RedisScript<List> SEND_CODE = script("send_code", List.class);
    private static final RedisScript<Long> UNDO_SEND = script("undo_send", Long.class);
    private static final RedisScript<String> HOLD_USERNAME = script("hold_username", String.class);
    private static final RedisScript<Long> RELEASE_USERNAME = script("release_username", Long.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESEND_CODE = script("resend_code", List.class);
    private static final RedisScript<Long> UNDO_RESEND = script("undo_resend", Long.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> VERIFY_OTP = script("verify_otp", List.class);
    private static final RedisScript<Long> END_SIGNUP = script("end_signup", Long.class);

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final AccountSignupProperties.Code code;
    private final AccountSignupProperties.Signup signup;

    public SignupStore(StringRedisTemplate redis, AccountSignupProperties settings, ObjectProvider<Clock> clock) {
        this.redis = redis;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.code = settings.code();
        this.signup = settings.signup();
    }

    // ── the username hold (step 6) ───────────────────────────────────────────

    /**
     * Holds the username for this sign-up for signup.username-hold-sec. True when it is now held by it: it was free,
     * or held by the current sign-up of the same email, which this one replaces. False: another sign-up holds it.
     */
    public boolean holdUsername(String username, String email, UUID signupId) {
        String answer = redis.execute(HOLD_USERNAME, List.of(usernameKey(username), emailKey(email)),
                signupId.toString(), String.valueOf(signup.usernameHoldSec()));
        return "HELD".equals(answer);
    }

    /** Whether a pending sign-up holds this username, ignoring capital letters (a profile rename, ACC-11, FR-SU-15). */
    public boolean usernameHeld(String username) {
        return Boolean.TRUE.equals(redis.hasKey(usernameKey(username)));
    }

    /** Lets the hold go if this sign-up still has it; a newer holder keeps it. */
    public void releaseUsername(String username, UUID signupId) {
        redis.execute(RELEASE_USERNAME, List.of(usernameKey(username)), signupId.toString());
    }

    // ── the code (step 7) and its undo ───────────────────────────────────────

    /**
     * send_code: checks the cooldown and the hourly limit of the email, replaces an older sign-up of it, and stores
     * this one with the code's hash for signup.pending-ttl-hours. Nothing changes unless the answer is Sent.
     */
    public SendResult sendCode(PendingSignup pending, String codeHash) {
        Instant now = clock.instant();
        Instant codeExpiresAt = now.plusSeconds(code.ttlSec());
        List<?> answer = redis.execute(SEND_CODE, sendKeys(pending.signupId(), pending.email()),
                pending.signupId().toString(), String.valueOf(Duration.ofHours(signup.pendingTtlHours()).toSeconds()),
                String.valueOf(code.resendCooldownSec()), String.valueOf(code.perEmailPerHour()),
                String.valueOf(COUNT_WINDOW.toSeconds()), pending.firstName(), pending.lastName(), pending.username(),
                pending.email(), pending.passwordHash(), codeHash, String.valueOf(codeExpiresAt.toEpochMilli()),
                String.valueOf(now.toEpochMilli()));
        if (answer == null || answer.size() != 2) {
            throw new IllegalStateException("send_code gave no answer");
        }
        int number = ((Number) answer.get(1)).intValue();
        return switch (String.valueOf(answer.get(0))) {
            case "OK" -> new SendResult.Sent(number);
            case "COOLDOWN" -> new SendResult.TooSoon(number);
            case "LIMIT" -> new SendResult.Limit(number);
            default -> throw new IllegalStateException("send_code answered " + answer.get(0));
        };
    }

    /** undo_send: the email could not be sent; the new sign-up goes and the send is given back to the limits. */
    public void undoSend(UUID signupId, String email) {
        redis.execute(UNDO_SEND, sendKeys(signupId, email), signupId.toString());
    }

    // ── resend (ACC-05) ──────────────────────────────────────────────────────

    /** The parts of a pending sign-up a resend needs; replaced: a newer sign-up of the email took over. */
    public record Pending(String username, String email, boolean replaced) {
    }

    /** The pending sign-up, if it is still there (its 24 h not over). */
    public Optional<Pending> pending(UUID signupId) {
        List<Object> parts = redis.opsForHash().multiGet(signupKey(signupId), List.of("username", "email",
                "replacedBy"));
        if (parts == null || parts.get(0) == null || parts.get(1) == null) {
            return Optional.empty();
        }
        return Optional.of(new Pending(parts.get(0).toString(), parts.get(1).toString(), parts.get(2) != null));
    }

    /**
     * resend_code: checks the sign-up again, the username hold, the email's cooldown and hourly limit and the
     * sign-up's resends; then the new code's hash replaces the old one (10 minutes, 5 tries) and the hold is renewed.
     * Nothing changes unless the answer is Sent.
     */
    public ResendResult resendCode(UUID signupId, Pending pending, String codeHash) {
        Instant codeExpiresAt = clock.instant().plusSeconds(code.ttlSec());
        String e = lower(pending.email());
        List<?> answer = redis.execute(RESEND_CODE, List.of(signupKey(signupId), usernameKey(pending.username()),
                cooldownKey(e), countKey(e)), signupId.toString(), String.valueOf(code.resendCooldownSec()),
                String.valueOf(code.perEmailPerHour()), String.valueOf(COUNT_WINDOW.toSeconds()),
                String.valueOf(code.resendsPerSignup()), String.valueOf(signup.usernameHoldSec()), codeHash,
                String.valueOf(codeExpiresAt.toEpochMilli()));
        if (answer == null || answer.isEmpty()) {
            throw new IllegalStateException("resend_code gave no answer");
        }
        String result = String.valueOf(answer.get(0));
        return switch (result) {
            case "OK" -> new ResendResult.Sent(number(answer));
            case "NOT_FOUND" -> new ResendResult.NotFound();
            case "REPLACED" -> new ResendResult.Replaced();
            case "TAKEN" -> new ResendResult.UsernameTaken();
            case "COOLDOWN" -> new ResendResult.TooSoon(number(answer));
            case "LIMIT" -> new ResendResult.Limit(number(answer));
            case "RESENDS_USED" -> new ResendResult.ResendsUsed();
            default -> throw new IllegalStateException("resend_code answered " + result);
        };
    }

    /** undo_resend: the email could not be sent; the cooldown, the hour's count and the resend are given back. */
    public void undoResend(UUID signupId, String email) {
        String e = lower(email);
        redis.execute(UNDO_RESEND, List.of(signupKey(signupId), cooldownKey(e), countKey(e)));
    }

    // ── verify (ACC-04) ──────────────────────────────────────────────────────

    /**
     * verify_otp: checks the sign-up and the typed code's hash in one atomic step. A wrong code uses one of
     * code.wrong-tries, and the last one deletes the code; a right code is deleted too (single use).
     */
    public VerifyResult verifyCode(UUID signupId, String codeHash) {
        List<?> answer = redis.execute(VERIFY_OTP, List.of(signupKey(signupId)), codeHash,
                String.valueOf(clock.millis()), String.valueOf(code.wrongTries()));
        if (answer == null || answer.isEmpty()) {
            throw new IllegalStateException("verify_otp gave no answer");
        }
        String result = String.valueOf(answer.get(0));
        return switch (result) {
            case "OK" -> verified(signupId, answer);
            case "WRONG" -> new VerifyResult.Wrong(number(answer));
            case "EXPIRED" -> new VerifyResult.Expired();
            case "NOT_FOUND" -> new VerifyResult.NotFound();
            case "REPLACED" -> new VerifyResult.Replaced();
            default -> throw new IllegalStateException("verify_otp answered " + result);
        };
    }

    /**
     * end_signup: the sign-up is over (its account exists, or FR-SU-13 refused it). Its hash goes; the email pointer
     * and the username hold go only while they still point to it.
     */
    public void endSignup(UUID signupId, String username, String email) {
        redis.execute(END_SIGNUP, List.of(signupKey(signupId), emailKey(email), usernameKey(username)),
                signupId.toString());
    }

    private static VerifyResult verified(UUID signupId, List<?> answer) {
        if (answer.size() != 6 || answer.subList(1, 6).contains(null)) {
            throw new IllegalStateException("verify_otp answered OK without the pending data");
        }
        return new VerifyResult.Verified(new PendingSignup(signupId, answer.get(1).toString(),
                answer.get(2).toString(), answer.get(3).toString(), answer.get(4).toString(),
                answer.get(5).toString()));
    }

    private static int number(List<?> answer) {
        if (answer.size() != 2) {
            throw new IllegalStateException("the script answered " + answer);
        }
        return ((Number) answer.get(1)).intValue();
    }

    // ── keys ─────────────────────────────────────────────────────────────────

    static String signupKey(UUID signupId) {
        return "signup:{" + signupId + "}";
    }

    static String emailKey(String email) {
        return "signup_email:{" + lower(email) + "}";
    }

    static String usernameKey(String username) {
        return "username:{" + lower(username) + "}";
    }

    private static List<String> sendKeys(UUID signupId, String email) {
        String e = lower(email);
        return List.of(signupKey(signupId), emailKey(email), cooldownKey(e), countKey(e));
    }

    private static String cooldownKey(String lowerEmail) {
        return "code_cooldown:{" + lowerEmail + "}";
    }

    private static String countKey(String lowerEmail) {
        return "code_count:{" + lowerEmail + "}";
    }

    private static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    private static <T> RedisScript<T> script(String name, Class<T> type) {
        return RedisScript.of(new ClassPathResource("redis/" + name + ".lua"), type);
    }
}
