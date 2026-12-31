package com.sparta.video.upload;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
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
 * credential itself is never logged. Part-URL requests extend it (VID-03); complete, cancel and the sweeper end it.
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

    static final int BYTES = 32;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final RedisScript<Long> ISSUE = RedisScript.of(new ClassPathResource("redis/credential_issue.lua"),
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

    /** Removes a credential at once (a start that failed after it was issued). */
    public void delete(String hash) {
        redis.delete(key(hash));
    }
}
