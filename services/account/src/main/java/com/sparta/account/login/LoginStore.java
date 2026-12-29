package com.sparta.account.login;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * The login lockout in Account Redis (ACC-06, FR-LI-03, §5.5): failures and locks are counted per email in lower
 * case, never per user, so an unknown email behaves exactly like a known one. Keys: fail:{email} (the failures in a
 * row) and lock:{email}; the email is the hash tag of §6.2. Nothing here logs a key: they hold emails.
 *
 * <p>A Redis that is down or slower than service.redis-command-timeout-ms throws, and the error handler answers 503
 * SERVICE_UNAVAILABLE: nobody logs in without the lockout check.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class LoginStore {

    @SuppressWarnings("rawtypes")   // a Lua table comes back as a List of String and Long
    private static final RedisScript<List> RECORD_FAILURE = script("record_failure", List.class);
    private static final RedisScript<Long> LOGIN_OK = script("login_ok", Long.class);

    /** What record_failure answered: failures left before the lock, or the lock's seconds left. */
    public sealed interface Failure {

        /** Counted; {@code left} more failures lock the email. */
        record Counted(int left) implements Failure {
        }

        /** The email is locked (by this failure or a parallel one) for {@code retryAfterSec}. */
        record Locked(int retryAfterSec) implements Failure {
        }
    }

    private final StringRedisTemplate redis;
    private final AccountLoginProperties.Login settings;

    public LoginStore(StringRedisTemplate redis, AccountLoginProperties settings) {
        this.redis = redis;
        this.settings = settings.login();
    }

    /** The email as every key and lookup uses it: trimmed and in lower case (FR-LI-01). */
    public static String normal(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * A short, stable stand-in for an email in logs (decision D17 a): the first 16 hex characters of SHA-256 of
     * {@link #normal}. It groups the log lines of one email without showing it; it is not secret, as a guessed email
     * can be hashed too, so it stays in our own logs.
     */
    public static String emailHash(String email) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(normal(email).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java has SHA-256", e);
        }
    }

    /** The seconds the email stays locked, or empty when it isn't. */
    public OptionalLong lockedFor(String email) {
        Long left = redis.getExpire(lockKey(email));
        if (left == null || left == -2) {   // -2: no such key
            return OptionalLong.empty();
        }
        return OptionalLong.of(left < 0 ? settings.lockSec() : Math.max(1, left));   // -1: a lock without an end
    }

    /** record_failure: one wrong login (or wrong current password, ACC-12) for this email. */
    public Failure recordFailure(String email) {
        List<?> answer = redis.execute(RECORD_FAILURE, List.of(failKey(email), lockKey(email)),
                String.valueOf(settings.maxFailures()), String.valueOf(settings.lockSec()));
        if (answer == null || answer.size() != 2) {
            throw new IllegalStateException("record_failure gave no answer");
        }
        int number = ((Number) answer.get(1)).intValue();
        return switch (String.valueOf(answer.get(0))) {
            case "COUNTED" -> new Failure.Counted(number);
            case "LOCKED" -> new Failure.Locked(number);
            default -> throw new IllegalStateException("record_failure answered " + answer.get(0));
        };
    }

    /** login_ok: the failure count starts again and a pending password reset ends (FR-FP-13). */
    public void loginOk(String email) {
        redis.execute(LOGIN_OK, List.of(failKey(email), resetKey(email)));
    }

    static String failKey(String email) {
        return "fail:{" + normal(email) + "}";
    }

    static String lockKey(String email) {
        return "lock:{" + normal(email) + "}";
    }

    /** ACC-08's pending reset of the account; its hash holds the resetId of reset_id:{resetId}. */
    static String resetKey(String email) {
        return "reset:{" + normal(email) + "}";
    }

    private static <T> RedisScript<T> script(String name, Class<T> type) {
        return RedisScript.of(new ClassPathResource("redis/" + name + ".lua"), type);
    }
}
