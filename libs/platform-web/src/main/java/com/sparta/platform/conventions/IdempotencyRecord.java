package com.sparta.platform.conventions;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Which request an idempotency record is for (CON-04): the operation ({@code scope}), whose request it is
 * ({@code owner}: the user id, or {@code ip:<address hash>} for public operations), the client's key, and the
 * SHA-256 of the normalised request, so the same key with other details is refused.
 *
 * <p>{@link #toString()} never shows the key: it ends up in logs.
 */
public record IdempotencyRecord(String scope, String owner, UUID key, String requestHash) {

    public static final int MAX_SCOPE = 80;
    public static final int MAX_OWNER = 64;
    private static final Pattern SHA_256_HEX = Pattern.compile("[0-9a-f]{64}");

    public IdempotencyRecord {
        if (scope == null || scope.isBlank() || scope.length() > MAX_SCOPE) {
            throw new IllegalArgumentException("scope must be 1 to " + MAX_SCOPE + " characters: " + scope);
        }
        if (owner == null || owner.isBlank() || owner.length() > MAX_OWNER) {
            throw new IllegalArgumentException("owner must be 1 to " + MAX_OWNER + " characters");
        }
        Objects.requireNonNull(key, "key");
        if (requestHash == null || !SHA_256_HEX.matcher(requestHash).matches()) {
            throw new IllegalArgumentException("requestHash must be 64 lowercase hex characters (SHA-256)");
        }
    }

    @Override
    public String toString() {
        return "IdempotencyRecord[scope=" + scope + "]";
    }
}
