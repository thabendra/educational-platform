package com.sparta.platform.conventions;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The opaque cursor of every scrolled list (CON-04): base64url of {sort values, last id, filter hash}, a dot, and
 * the HMAC-SHA256 of that text with the service's cursor key.
 *
 * <p>{@link #decode} accepts a cursor signed with the current key or the previous one, so cursors handed out before
 * a key rotation keep working for one more period. A changed cursor, a key two rotations old, a cursor made for
 * another filter, or text that is no cursor at all: all give {@code INVALID_CURSOR} on the field {@code after}
 * ("The list changed. Reload it."). The cursor and the keys never appear in an error message.
 */
public final class CursorCodec {

    /** Keys shorter than this are refused: HMAC-SHA256 wants at least 256 bits. */
    public static final int MIN_KEY_BYTES = 32;

    /** Longer text is refused before any work is done; real cursors are a few hundred characters. */
    static final int MAX_CURSOR_LENGTH = 4096;

    private static final String ALGORITHM = "HmacSHA256";
    private static final String FIELD = "after";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Where the next page starts: the sort values and the id of the last item already shown. */
    public record Position(List<String> sortValues, String lastId) {
    }

    /** What the cursor holds, with short names to keep it small. */
    record Payload(List<String> s, String id, String f) {
    }

    private final SecretKeySpec current;
    private final SecretKeySpec previous;

    /** {@code previousKey} may be null: then only the current key is accepted. */
    public CursorCodec(byte[] currentKey, byte[] previousKey) {
        this.current = key(Objects.requireNonNull(currentKey, "currentKey"), "current");
        this.previous = previousKey == null ? null : key(previousKey, "previous");
    }

    /** Keys as base64 text (the form Secrets Manager keeps them in); a blank previous key means none. */
    public static CursorCodec fromBase64(String currentKey, String previousKey) {
        return new CursorCodec(decodeKey(currentKey, "current"),
                previousKey == null || previousKey.isBlank() ? null : decodeKey(previousKey, "previous"));
    }

    /** The cursor that continues after {@code lastId}; sort values may contain null (a sort column with no value). */
    public String encode(List<String> sortValues, String lastId, String filterHash) {
        Objects.requireNonNull(sortValues, "sortValues");
        Objects.requireNonNull(lastId, "lastId");
        Objects.requireNonNull(filterHash, "filterHash");
        String body = ENCODER.encodeToString(JSON.writeValueAsBytes(new Payload(sortValues, lastId, filterHash)));
        return body + "." + ENCODER.encodeToString(sign(body, current));
    }

    /**
     * The position in {@code cursor}, if it is signed with the current or the previous key and was made for
     * {@code filterHash}; otherwise {@code INVALID_CURSOR}.
     */
    public Position decode(String cursor, String filterHash) {
        Objects.requireNonNull(filterHash, "filterHash");
        if (cursor == null || cursor.length() > MAX_CURSOR_LENGTH) {
            throw invalid();
        }
        int dot = cursor.indexOf('.');
        if (dot <= 0 || dot != cursor.lastIndexOf('.')) {
            throw invalid();
        }
        String body = cursor.substring(0, dot);
        byte[] signature = base64(cursor.substring(dot + 1));
        if (!signedWith(current, body, signature) && (previous == null || !signedWith(previous, body, signature))) {
            throw invalid();
        }
        Payload payload;
        try {
            payload = JSON.readValue(base64(body), Payload.class);
        } catch (JacksonException e) {
            throw invalid();
        }
        if (payload == null || payload.s() == null || payload.id() == null || !filterHash.equals(payload.f())) {
            throw invalid();
        }
        return new Position(Collections.unmodifiableList(new ArrayList<>(payload.s())), payload.id());
    }

    /**
     * The fingerprint of a list's filter values (for example the search text and the status), so a cursor only
     * works with the filter it was made for. Every part counts, in order; null differs from "null" and from "".
     */
    public static String filterHash(Object... parts) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        for (Object part : parts == null ? new Object[] {null} : parts) {
            if (part == null) {
                digest.update((byte) 0);
            } else {
                byte[] bytes = part.toString().getBytes(StandardCharsets.UTF_8);
                digest.update((byte) 1);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
        }
        return ENCODER.encodeToString(digest.digest());
    }

    private static boolean signedWith(SecretKeySpec key, String body, byte[] signature) {
        return MessageDigest.isEqual(sign(body, key), signature);   // constant time
    }

    private static byte[] sign(String body, SecretKeySpec key) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return mac.doFinal(body.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    private static byte[] base64(String text) {
        try {
            return DECODER.decode(text);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static SpartaException invalid() {
        return new SpartaException(ErrorCode.INVALID_CURSOR, FIELD);
    }

    private static SecretKeySpec key(byte[] bytes, String which) {
        if (bytes.length < MIN_KEY_BYTES) {
            throw new IllegalArgumentException("the " + which + " cursor key must be at least "
                    + MIN_KEY_BYTES + " bytes");
        }
        return new SecretKeySpec(bytes.clone(), ALGORITHM);
    }

    private static byte[] decodeKey(String text, String which) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("the " + which + " cursor key is missing");
        }
        try {
            return Base64.getDecoder().decode(text.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the " + which + " cursor key is not base64");   // never the key itself
        }
    }
}
