package com.sparta.account.reset;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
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
 * The pending password resets in Account Redis (ACC-08, §8.6), through the Lua scripts start_reset, resend_reset and
 * undo_reset (decision D34 a): each is one atomic step.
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

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final AccountSignupProperties.Code code;

    public ResetStore(StringRedisTemplate redis, AccountSignupProperties settings, ObjectProvider<Clock> clock) {
        this.redis = redis;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.code = settings.code();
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
