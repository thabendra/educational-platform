package com.sparta.account.session;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.sparta.account.jwt.Role;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * The sessions in Account Redis (ACC-02, §8.6), through the Lua scripts in resources/redis: each is one atomic step,
 * so two refreshes with one token never both win. Keys: session:{sid} (hash), rt:{refreshHash} → sid,
 * rt_used:{refreshHash} (hash, reuse detection and the one repeat), user_sessions:{userId} (set of sids). A
 * session's life is its key's TTL. Only token hashes reach Redis, and nothing here logs a key: they hold hashes.
 *
 * <p>A Redis that is down or slower than service.redis-command-timeout-ms throws, and the error handler answers
 * 503 SERVICE_UNAVAILABLE: no token is ever given without a session.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SessionStore {

    private static final RedisScript<String> CREATE = script("create_session", String.class);
    @SuppressWarnings("rawtypes")   // a Lua table comes back as a List of Long and String
    private static final RedisScript<List> ROTATE = script("rotate_refresh", List.class);
    private static final RedisScript<Long> END = script("end_sessions", Long.class);

    private final StringRedisTemplate redis;
    private final AccountSessionProperties settings;

    public SessionStore(StringRedisTemplate redis, AccountSessionProperties settings) {
        this.redis = redis;
        this.settings = settings;
    }

    /** create_session: a new session whose one working refresh token has this hash; it lives ttlSec(rememberMe). */
    public void create(UUID sid, UUID userId, Role role, String refreshHash, boolean rememberMe, Instant now) {
        redis.execute(CREATE, List.of(sessionKey(sid), tokenKey(refreshHash), userSessionsKey(userId)),
                sid.toString(), userId.toString(), role.name(), refreshHash, rememberMe ? "1" : "0",
                String.valueOf(now.toEpochMilli()), String.valueOf(settings.ttlSec(rememberMe) * 1000));
    }

    /**
     * rotate_refresh: the token of this hash is replaced by the one of newHash, or was used before (the one repeat
     * of CR-17, else reuse), or has no session. active: the user did something since the last refresh (FR-LI-06).
     */
    public Rotation rotate(String refreshHash, String newHash, Instant now, boolean active) {
        AccountSessionProperties.Session s = settings.session();
        List<?> answer = redis.execute(ROTATE,
                List.of(tokenKey(refreshHash), usedTokenKey(refreshHash), tokenKey(newHash)),
                refreshHash, newHash, String.valueOf(now.toEpochMilli()), String.valueOf(s.refreshRepeatSec() * 1000L),
                String.valueOf(s.idleTtlSec() * 1000L), String.valueOf(s.rememberMeTtlSec() * 1000L),
                active ? "1" : "0");
        if (answer == null || answer.isEmpty()) {
            throw new IllegalStateException("rotate_refresh gave no answer");
        }
        return switch (String.valueOf(answer.get(0))) {
            case "OK" -> new Rotation.Rotated(UUID.fromString((String) answer.get(1)),
                    UUID.fromString((String) answer.get(2)), "1".equals(answer.get(3)),
                    Instant.ofEpochMilli(Long.parseLong((String) answer.get(4))),
                    Math.ceilDiv(((Number) answer.get(5)).longValue(), 1000),
                    ((Number) answer.get(6)).intValue() == 1);
            case "EXPIRED" -> new Rotation.Expired();
            case "REUSED" -> new Rotation.Reused(UUID.fromString((String) answer.get(1)));
            default -> throw new IllegalStateException("rotate_refresh answered " + answer.get(0));
        };
    }

    /** end_sessions: every session of the user (logout everywhere, suspension, reuse). Returns how many ended. */
    public long endAll(UUID userId) {
        return end(userSessionsKey(userId), "ALL", "");
    }

    /** end_sessions: every session of the user but the one of this token (a password change keeps the current). */
    public long endAllExcept(UUID userId, String keepRefreshHash) {
        return end(userSessionsKey(userId), "EXCEPT", keepRefreshHash);
    }

    /** end_sessions: the session whose working refresh token has this hash (a refresh that may not go on). */
    public long endOne(String refreshHash) {
        return end(tokenKey(refreshHash), "TOKEN", "");
    }

    /**
     * end_sessions TOKEN_OF: the session of this refresh token, only when it belongs to this user (logout, ACC-07).
     * Another user's token, an unknown or an ended one changes nothing. Returns 1 when a session ended, else 0.
     */
    public long endOneOf(String refreshHash, UUID userId) {
        return end(tokenKey(refreshHash), "TOKEN_OF", userId.toString());
    }

    /**
     * Whether the session of this refresh token is a Remember me session of this user (ACC-12 keeps it for the new
     * session, decision D49 a). False for an unknown or ended token, or another user's. Two reads: a session that
     * ends in between reads as no session.
     */
    public boolean rememberMe(String refreshHash, UUID userId) {
        String sid = redis.opsForValue().get(tokenKey(refreshHash));
        if (sid == null) {
            return false;
        }
        List<Object> fields = redis.opsForHash().multiGet(sessionKey(UUID.fromString(sid)),
                List.of("userId", "rememberMe"));
        return userId.toString().equals(fields.get(0)) && "1".equals(fields.get(1));
    }

    private long end(String key, String mode, String keep) {
        Long ended = redis.execute(END, List.of(key), mode, keep);
        return ended == null ? 0 : ended;
    }

    // ── keys ─────────────────────────────────────────────────────────────────

    static String sessionKey(UUID sid) {
        return "session:{" + sid + "}";
    }

    static String tokenKey(String refreshHash) {
        return "rt:{" + refreshHash + "}";
    }

    static String usedTokenKey(String refreshHash) {
        return "rt_used:{" + refreshHash + "}";
    }

    static String userSessionsKey(UUID userId) {
        return "user_sessions:{" + userId + "}";
    }

    private static <T> RedisScript<T> script(String name, Class<T> type) {
        return RedisScript.of(new ClassPathResource("redis/" + name + ".lua"), type);
    }
}
