package com.sparta.video.upload;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The upload credential (VID-02, A-12, NFR-SE-15): the upload's own key, so its calls (part URLs, complete, pause,
 * resume, cancel) don't need the JWT and the upload survives a logout or a password reset (FR-FP-15).
 *
 * <pre>
 *   credential  256 random bits, base64url (43 characters): sent once in the 201, then as X-Upload-Token
 *   Video Redis upcred:{sha256 hex of it} → videoId, uploadId, vendorId, createdAt (epoch ms)
 *               lives credential-idle-sec (900 s) after its last use, never past credential-max-hours (24 h)
 * </pre>
 *
 * Only the hash is stored, in Redis and in uploads.credential_hash, so neither can be used as a credential. The
 * credential itself is never logged. Part-URL requests extend it ({@link #touch}, VID-03); complete, cancel and the
 * sweeper end it ({@link #end}, CR-24): for ended-credential-ttl-sec (600 s) it can only hear the result again.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadCredentials {

    /** A new credential and its hash. toString never shows the credential. */
    public record Issued(String credential, String hash) {

        @Override
        public String toString() {
            return "Issued[credential=<hidden>, hash=" + hash + "]";
        }
    }

    /** How an upload ended (CR-24), as an ended credential remembers it. */
    public enum EndState {
        COMPLETED, CANCELLED, ENDED
    }

    /** What a credential says about a call. */
    public sealed interface Touched {
    }

    /** Valid for the call's upload (and extended, when asked). */
    public record Valid(UUID videoId, UUID vendorId) implements Touched {
    }

    /** The upload ended; the credential can only hear the result again. */
    public record Ended(UUID videoId, UUID vendorId, EndState state) implements Touched {
    }

    static final int BYTES = 32;
    /** A credential's length (43 base64url characters); a header of another length is never one. */
    static final int LENGTH = 43;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final RedisScript<Long> ISSUE = RedisScript.of(new ClassPathResource("redis/credential_issue.lua"),
            Long.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> TOUCH = RedisScript.of(new ClassPathResource("redis/credential_touch.lua"),
            List.class);
    private static final RedisScript<Long> END = RedisScript.of(new ClassPathResource("redis/credential_end.lua"),
            Long.class);

    private final StringRedisTemplate redis;
    private final UploadProperties settings;

    public UploadCredentials(StringRedisTemplate redis, UploadProperties settings) {
        this.redis = redis;
        this.settings = settings;
    }

    /** The Redis key of a credential's hash. The braces keep a hash tag, as Account's keys do. */
    public static String key(String hash) {
        return "upcred:{" + hash + "}";
    }

    /** The lower-case hex SHA-256 of a credential (64 characters, uploads.credential_hash). */
    public static String hash(String credential) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(credential.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java runtime", e);
        }
    }

    /** A new credential, stored for the upload with its idle life. */
    public Issued issue(UUID videoId, UUID uploadId, UUID vendorId, Instant createdAt) {
        byte[] random = new byte[BYTES];
        RANDOM.nextBytes(random);
        String credential = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String hash = hash(credential);
        redis.execute(ISSUE, List.of(key(hash)), videoId.toString(), uploadId.toString(), vendorId.toString(),
                Long.toString(createdAt.toEpochMilli()), Long.toString(settings.credentialIdle().toMillis()));
        return new Issued(credential, hash);
    }

    /**
     * Checks X-Upload-Token for this upload, in one Redis call (NFR-SE-14), and extends it when asked (a part-URL
     * request, resume): missing, malformed, another upload's or past its longest life → UPLOAD_CREDENTIAL_INVALID.
     */
    public Touched touch(String credential, UUID uploadId, boolean extend, Instant now) {
        return touch(credential, uploadId, extend ? settings.credentialIdle() : null, now);
    }

    /**
     * The same check, setting the credential's life to {@code life} (never past its longest life); null leaves it as
     * it is. A manual pause gives it manual-pause-delete-min, so it lives as long as the pause may (decision D138 a).
     */
    public Touched touch(String credential, UUID uploadId, Duration life, Instant now) {
        if (credential == null || credential.length() != LENGTH) {
            throw invalid();
        }
        List<?> reply = redis.execute(TOUCH, List.of(key(hash(credential))), uploadId.toString(),
                Long.toString(now.toEpochMilli()), Long.toString(settings.credentialMaxAge().toMillis()),
                Long.toString(life == null ? 0 : life.toMillis()), life == null ? "0" : "1");
        String result = reply == null || reply.isEmpty() ? "INVALID" : String.valueOf(reply.getFirst());
        return switch (result) {
            case "OK" -> new Valid(uuid(reply.get(1)), uuid(reply.get(2)));
            case "ENDED" -> new Ended(uuid(reply.get(1)), uuid(reply.get(2)),
                    EndState.valueOf(String.valueOf(reply.get(3))));
            default -> throw invalid();
        };
    }

    /**
     * The upload ended: the credential keeps only the state, for ended-credential-ttl-sec, never extended. False when
     * it is gone or already ended (the first end stays).
     */
    public boolean end(String hash, EndState state) {
        Long ended = redis.execute(END, List.of(key(hash)), state.name(),
                Long.toString(settings.endedCredentialTtl().toMillis()));
        return ended != null && ended == 1;
    }

    private static UUID uuid(Object value) {
        return UUID.fromString(String.valueOf(value));
    }

    private static SpartaException invalid() {
        return new SpartaException(ErrorCode.UPLOAD_CREDENTIAL_INVALID);
    }

    /** Removes a credential at once (a start that failed after it was issued). */
    public void delete(String hash) {
        redis.delete(key(hash));
    }
}
