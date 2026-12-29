package com.sparta.account.reset;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.sparta.account.signup.AccountSignupProperties;
import com.sparta.account.signup.SendResult;

/**
 * The pending password resets in Account Redis (ACC-08, §8.6), through the Lua scripts start_reset, resend_reset,
 * undo_reset (decision D34 a), verify_reset (ACC-09, decision D39 a), and take_reset_token, restore_reset_token and
 * end_reset (ACC-10, decision D43 a): each is one atomic step.
 *
 * <ul>
 *   <li>reset:{email} holds the current reset of an email: resetId, userId, decoy, codeHash, codeExpiresAt, tries,
 *       used, for {@link #RESET_TTL}. reset_id:{resetId} points to the email for as long.</li>
 *   <li>Every request gets a reset, a decoy too (FR-FP-10): its hash is random, so no typed code can ever match, and
 *       the later steps behave the same for every email (FR-FP-02).</li>
 *   <li>The limits are the sign-up's keys, code_cooldown:{email} and code_count:{email} (FR-FP-03, FR-SU-14).</li>
 * </ul>
 * Emails are in lower case in the keys. Nothing here logs a key: they hold emails.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ResetStore {

    /** reset:{email} and reset_id:{resetId} last 1 hour (ACC-08 redis). */
    static final Duration RESET_TTL = Duration.ofHours(1);

    /** code_count:{email} counts the codes of one hour, sign-up and reset together (FR-SU-14). */
    static final Duration COUNT_WINDOW = Duration.ofHours(1);

    @SuppressWarnings("rawtypes")   // a Lua table comes back as a List of Long and String
    private static final RedisScript<List> START_RESET = script("start_reset", List.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESEND_RESET = script("resend_reset", List.class);
    private static final RedisScript<Long> UNDO_RESET = script("undo_reset", Long.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> VERIFY_RESET = script("verify_reset", List.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> TAKE_TOKEN = script("take_reset_token", List.class);
    private static final RedisScript<Long> RESTORE_TOKEN = script("restore_reset_token", Long.class);
    private static final RedisScript<Long> END_RESET = script("end_reset", Long.class);

    private static final SecureRandom RANDOM = new SecureRandom();

    /** What resend_reset answered. */
    public sealed interface ResendAnswer {

        /** The new hash is stored; userId is null for a decoy, which gets no email. */
        record Sent(int sentThisHour, UUID userId, boolean decoy) implements ResendAnswer {
        }

        /** No reset with this id, or no longer the email's current one: 404 RESET_NOT_FOUND. */
        record NotFound() implements ResendAnswer {
        }

        /** The 60 s cooldown is running: 429 RESEND_TOO_SOON with details.retryAfterSec. */
        record TooSoon(int retryAfterSec) implements ResendAnswer {
        }

        /** The hourly limit is used up: 429 CODE_LIMIT. */
        record Limit(int retryAfterSec) implements ResendAnswer {
        }
    }

    /** What verify_reset answered (ACC-09). */
    public sealed interface VerifyAnswer {

        /** The code was right: the reset is used and its token stored for reset.token-ttl-sec. */
        record Verified(UUID userId) implements VerifyAnswer {
        }

        /** 400 CODE_INVALID with details.triesLeft; at 0 the code is gone (CODE_EXPIRED from then on). */
        record Wrong(int triesLeft) implements VerifyAnswer {
        }

        /** 400 CODE_EXPIRED: past its 10 minutes, its tries used up, or never received (the email failed). */
        record Expired() implements VerifyAnswer {
        }

        /** 404 RESET_NOT_FOUND: no such reset, or it ended (its hour, or a login, FR-FP-13). */
        record NotFound() implements VerifyAnswer {
        }

        /** 410 CODE_REPLACED: a newer request of the email took over (FR-FP-04). */
        record Replaced() implements VerifyAnswer {
        }

        /** 409 CODE_ALREADY_USED: the right code was already sent once (FR-FP-11). */
        record Used() implements VerifyAnswer {
        }
    }

    /**
     * A reset token taken by take_reset_token (ACC-10): gone from Redis, and its parts kept for a restore.
     *
     * @param expiresAt when the token would have ended (the app's clock), so a restore gives back only the time left
     */
    public record Taken(UUID userId, UUID resetId, Instant expiresAt) {
    }

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final AccountSignupProperties.Code code;
    private final AccountResetProperties.Reset reset;

    public ResetStore(StringRedisTemplate redis, AccountSignupProperties settings, AccountResetProperties resets,
            ObjectProvider<Clock> clock) {
        this.redis = redis;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.code = settings.code();
        this.reset = resets.reset();
    }

    /**
     * start_reset: checks the email's cooldown and hourly limit, then makes this the email's current reset, which
     * replaces an older one (FR-FP-04). Nothing changes unless the answer is Sent.
     *
     * @param userId the ACTIVE account of the email, or null for a decoy
     * @param codeHash the code's hash ({@link com.sparta.account.signup.SignupCodes#hash} of the resetId and the
     *        code); ignored for a decoy, which gets a random one
     */
    public SendResult start(UUID resetId, String email, UUID userId, String codeHash) {
        String e = lower(email);
        boolean decoy = userId == null;
        List<?> answer = redis.execute(START_RESET, List.of(resetKey(e), resetIdKey(resetId), cooldownKey(e),
                countKey(e)), resetId.toString(), String.valueOf(RESET_TTL.toSeconds()),
                String.valueOf(code.resendCooldownSec()), String.valueOf(code.perEmailPerHour()),
                String.valueOf(COUNT_WINDOW.toSeconds()), e, decoy ? "" : userId.toString(), decoy ? "1" : "0",
                decoy ? randomHash() : codeHash, codeExpiresAt());
        if (answer == null || answer.size() != 2) {
            throw new IllegalStateException("start_reset gave no answer");
        }
        int number = ((Number) answer.get(1)).intValue();
        return switch (String.valueOf(answer.get(0))) {
            case "OK" -> new SendResult.Sent(number);
            case "COOLDOWN" -> new SendResult.TooSoon(number);
            case "LIMIT" -> new SendResult.Limit(number);
            default -> throw new IllegalStateException("start_reset answered " + answer.get(0));
        };
    }

    /**
     * resend_reset: a new code for the reset, while it is its email's current one; checks the cooldown and the
     * hourly limit. A real reset stores codeHash, a decoy a random hash. Nothing changes unless the answer is Sent.
     */
    public ResendAnswer resend(UUID resetId, String codeHash) {
        List<?> answer = redis.execute(RESEND_RESET, List.of(resetIdKey(resetId)), resetId.toString(),
                String.valueOf(code.resendCooldownSec()), String.valueOf(code.perEmailPerHour()),
                String.valueOf(COUNT_WINDOW.toSeconds()), codeHash, randomHash(), codeExpiresAt());
        if (answer == null || answer.isEmpty()) {
            throw new IllegalStateException("resend_reset gave no answer");
        }
        String result = String.valueOf(answer.get(0));
        return switch (result) {
            case "OK" -> sent(answer);
            case "NOT_FOUND" -> new ResendAnswer.NotFound();
            case "COOLDOWN" -> new ResendAnswer.TooSoon(number(answer));
            case "LIMIT" -> new ResendAnswer.Limit(number(answer));
            default -> throw new IllegalStateException("resend_reset answered " + result);
        };
    }

    /** The email of a reset id, for the code email of a resend; null when the reset is gone. */
    public String emailOf(UUID resetId) {
        return redis.opsForValue().get(resetIdKey(resetId));
    }

    /**
     * undo_reset: the email could not be sent; the code goes and the send is given back to the limits, while this
     * reset is still the email's current one.
     */
    public void undo(UUID resetId, String email) {
        String e = lower(email);
        redis.execute(UNDO_RESET, List.of(resetKey(e), cooldownKey(e), countKey(e)), resetId.toString());
    }

    /**
     * verify_reset: checks the typed code against the email's current reset in one atomic step; a right one marks the
     * reset used and stores reset_tok:{tokenHash} = {userId, resetId} for reset.token-ttl-sec (decision D39 a).
     *
     * @param codeHash {@link com.sparta.account.signup.SignupCodes#hash} of the resetId and the typed code
     * @param tokenHash the SHA-256 of the new reset token (only the hash is stored, FR-FP-12)
     */
    public VerifyAnswer verify(UUID resetId, String codeHash, String tokenHash) {
        List<?> answer = redis.execute(VERIFY_RESET, List.of(resetIdKey(resetId), tokenKey(tokenHash)),
                resetId.toString(), codeHash, String.valueOf(clock.millis()), String.valueOf(code.wrongTries()),
                String.valueOf(reset.tokenTtlSec()));
        if (answer == null || answer.isEmpty()) {
            throw new IllegalStateException("verify_reset gave no answer");
        }
        String result = String.valueOf(answer.get(0));
        return switch (result) {
            case "OK" -> verified(answer);
            case "WRONG" -> new VerifyAnswer.Wrong(number(answer));
            case "EXPIRED" -> new VerifyAnswer.Expired();
            case "NOT_FOUND" -> new VerifyAnswer.NotFound();
            case "REPLACED" -> new VerifyAnswer.Replaced();
            case "USED" -> new VerifyAnswer.Used();
            default -> throw new IllegalStateException("verify_reset answered " + result);
        };
    }

    /**
     * take_reset_token: takes the token in one atomic step, as the spec's GETDEL (decision D43 a): of two completes
     * with one token only one gets it. The caller compares its resetId with the path's.
     *
     * @param tokenHash the SHA-256 of the typed reset token
     * @return the taken token, or empty when there is none (never made, used, or past its 10 minutes)
     */
    public Optional<Taken> take(String tokenHash) {
        List<?> answer = redis.execute(TAKE_TOKEN, List.of(tokenKey(tokenHash)));
        if (answer == null || answer.isEmpty()) {
            throw new IllegalStateException("take_reset_token gave no answer");
        }
        String result = String.valueOf(answer.get(0));
        if ("NOT_FOUND".equals(result)) {
            return Optional.empty();
        }
        if (!"OK".equals(result) || answer.size() != 4) {
            throw new IllegalStateException("take_reset_token answered " + result);
        }
        long left = ((Number) answer.get(3)).longValue();
        return Optional.of(new Taken(UUID.fromString(String.valueOf(answer.get(1))),
                UUID.fromString(String.valueOf(answer.get(2))), clock.instant().plusMillis(left)));
    }

    /**
     * restore_reset_token: puts a taken token back for only the time it had left (PASSWORD_SAME_AS_CURRENT, AC-6,
     * or the database failed); nothing when that time is over.
     *
     * @return whether it was put back
     */
    public boolean restore(String tokenHash, Taken taken) {
        long left = taken.expiresAt().toEpochMilli() - clock.millis();
        if (left <= 0) {
            return false;
        }
        Long put = redis.execute(RESTORE_TOKEN, List.of(tokenKey(tokenHash)), taken.userId().toString(),
                taken.resetId().toString(), String.valueOf(left));
        return put != null && put == 1;
    }

    /**
     * end_reset: after the new password is saved, the lockout ends (FR-FP-07) and the email's pending reset with its
     * pointers (FR-FP-13), in one atomic step.
     *
     * @param email   the account's email (the users table keeps it in its normal form)
     * @param resetId the completed reset
     */
    public void end(String email, UUID resetId) {
        String e = lower(email);
        redis.execute(END_RESET, List.of(failKey(e), lockKey(e), resetKey(e), resetIdKey(resetId)));
    }

    private static VerifyAnswer verified(List<?> answer) {
        String userId = answer.size() == 2 ? String.valueOf(answer.get(1)) : "";
        if (userId.isEmpty()) {   // a decoy has no code that matches: never a token without an account
            throw new IllegalStateException("verify_reset answered OK without a user");
        }
        return new VerifyAnswer.Verified(UUID.fromString(userId));
    }

    private static ResendAnswer sent(List<?> answer) {
        if (answer.size() != 4) {
            throw new IllegalStateException("resend_reset answered OK without the reset's parts");
        }
        boolean decoy = !"0".equals(String.valueOf(answer.get(3)));
        String userId = String.valueOf(answer.get(2));
        return new ResendAnswer.Sent(((Number) answer.get(1)).intValue(),
                decoy || userId.isEmpty() ? null : UUID.fromString(userId), decoy);
    }

    private static int number(List<?> answer) {
        if (answer.size() != 2) {
            throw new IllegalStateException("the script answered " + answer);
        }
        return ((Number) answer.get(1)).intValue();
    }

    private String codeExpiresAt() {
        Instant now = clock.instant();
        return String.valueOf(now.plusSeconds(code.ttlSec()).toEpochMilli());
    }

    /** 32 random bytes as hex: the form of a real hash, and no 6-digit code has it. */
    static String randomHash() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    // ── keys ─────────────────────────────────────────────────────────────────

    static String resetKey(String lowerEmail) {
        return "reset:{" + lowerEmail + "}";
    }

    static String resetIdKey(UUID resetId) {
        return "reset_id:{" + resetId + "}";
    }

    static String tokenKey(String tokenHash) {
        return "reset_tok:{" + tokenHash + "}";
    }

    /** The login's keys (ACC-06, LoginStore): the failures in a row and the lockout of an email. */
    static String failKey(String lowerEmail) {
        return "fail:{" + lowerEmail + "}";
    }

    static String lockKey(String lowerEmail) {
        return "lock:{" + lowerEmail + "}";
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
