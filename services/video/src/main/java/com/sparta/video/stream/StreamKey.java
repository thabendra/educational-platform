package com.sparta.video.stream;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The key Video signs the stream cookies with (VID-10, D153 a): the secret sparta/video/cloudfront-key, mounted as a
 * file (video.stream.key-file) holding {@code {"key-pair-id": ..., "private-key": PEM}}. Terraform writes the PEM as
 * PKCS#1 (BEGIN RSA PRIVATE KEY); PKCS#8 (BEGIN PRIVATE KEY) is read too.
 *
 * <p>Video refuses to start without a valid key: no key, no streams. Then, at the first use after every
 * video.secrets.refresh-sec, the file is read again: a changed, valid key replaces the old one (a rotation, PLT-16); an
 * unreadable or invalid file keeps the old key and logs WARN {@code stream.key_refused}. The private key never reaches
 * a log: only its key pair id does.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class StreamKey {

    /** The key pair id CloudFront knows the public key by, and the private key. */
    public record Key(String keyPairId, PrivateKey privateKey) {
        @Override
        public String toString() {
            return "Key[keyPairId=" + keyPairId + ", privateKey=hidden]";
        }
    }

    /** A key file that can't be used; the message never holds the key. */
    static final class InvalidKeyException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidKeyException(String message) {
            super(message);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(StreamKey.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PKCS1 = "RSA PRIVATE KEY";
    private static final String PKCS8 = "PRIVATE KEY";

    private final Path file;
    private final Duration refresh;
    private final Clock clock;

    private volatile Key key;
    private volatile String lastText;
    private volatile Instant nextRead;

    public StreamKey(StreamSettings settings, ObjectProvider<Clock> clock) {
        this.file = settings.stream().keyFile();
        this.refresh = Duration.ofSeconds(settings.secrets().refreshSec());
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        try {
            this.lastText = Files.readString(file, StandardCharsets.UTF_8);
            this.key = parse(lastText);
        } catch (IOException e) {
            throw new IllegalStateException("Video can't start: the stream key file " + file + " can't be read ("
                    + e.getClass().getSimpleName() + ")");
        } catch (InvalidKeyException e) {
            throw new IllegalStateException("Video can't start: the stream key file is invalid: " + e.getMessage());
        }
        this.nextRead = this.clock.instant().plus(refresh);
        loaded(key);
    }

    /** The key to sign with now; the file is read again once refresh-sec has passed. */
    public Key current() {
        if (!clock.instant().isBefore(nextRead)) {
            refresh();
        }
        return key;
    }

    private synchronized void refresh() {
        Instant now = clock.instant();
        if (now.isBefore(nextRead)) {
            return;   // another thread just read it
        }
        nextRead = now.plus(refresh);
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            refused("the file can't be read (" + e.getClass().getSimpleName() + ")");
            return;
        }
        if (text.equals(lastText)) {
            return;
        }
        try {
            key = parse(text);
        } catch (InvalidKeyException e) {
            refused(e.getMessage());
            return;
        }
        lastText = text;
        loaded(key);
    }

    /** The key of the secret's JSON. */
    static Key parse(String json) throws InvalidKeyException {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JacksonException e) {
            throw new InvalidKeyException("not JSON");
        }
        String keyPairId = text(root, "key-pair-id");
        String pem = text(root, "private-key");
        return new Key(keyPairId, privateKey(pem));
    }

    private static String text(JsonNode root, String field) throws InvalidKeyException {
        JsonNode value = root == null ? null : root.get(field);
        if (value == null || !value.isString() || value.asString().isBlank()) {
            throw new InvalidKeyException(field + " is missing");
        }
        return value.asString().strip();
    }

    /** An RSA private key from PEM, PKCS#1 or PKCS#8. */
    static PrivateKey privateKey(String pem) throws InvalidKeyException {
        String type = pem.contains("BEGIN " + PKCS1) ? PKCS1 : pem.contains("BEGIN " + PKCS8) ? PKCS8 : null;
        if (type == null) {
            throw new InvalidKeyException("private-key is not an RSA private key in PEM");
        }
        int start = pem.indexOf("-----BEGIN " + type + "-----") + ("-----BEGIN " + type + "-----").length();
        int end = pem.indexOf("-----END " + type + "-----");
        if (end < start) {
            throw new InvalidKeyException("private-key has no END line");
        }
        byte[] der;
        try {
            der = Base64.getDecoder().decode(pem.substring(start, end).replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            throw new InvalidKeyException("private-key is not base64");
        }
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(
                    type.equals(PKCS1) ? pkcs8(der) : der));
        } catch (GeneralSecurityException e) {
            throw new InvalidKeyException("private-key is not a valid RSA key");
        }
    }

    /** PKCS#1's RSAPrivateKey inside PKCS#8's PrivateKeyInfo: version 0, rsaEncryption, the key as an octet string. */
    static byte[] pkcs8(byte[] pkcs1) {
        byte[] version = {0x02, 0x01, 0x00};
        byte[] algorithm = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01,
            0x01, 0x05, 0x00};
        byte[] octets = der(0x04, pkcs1);
        byte[] body = new byte[version.length + algorithm.length + octets.length];
        System.arraycopy(version, 0, body, 0, version.length);
        System.arraycopy(algorithm, 0, body, version.length, algorithm.length);
        System.arraycopy(octets, 0, body, version.length + algorithm.length, octets.length);
        return der(0x30, body);
    }

    /** A DER element: its tag, its length (short or long form), its content. */
    private static byte[] der(int tag, byte[] content) {
        int length = content.length;
        byte[] head;
        if (length < 0x80) {
            head = new byte[] {(byte) tag, (byte) length};
        } else {
            int bytes = length > 0xffffff ? 4 : length > 0xffff ? 3 : length > 0xff ? 2 : 1;
            head = new byte[2 + bytes];
            head[0] = (byte) tag;
            head[1] = (byte) (0x80 | bytes);
            for (int i = 0; i < bytes; i++) {
                head[2 + i] = (byte) (length >>> (8 * (bytes - 1 - i)));
            }
        }
        byte[] element = new byte[head.length + length];
        System.arraycopy(head, 0, element, 0, head.length);
        System.arraycopy(content, 0, element, head.length, length);
        return element;
    }

    private static void loaded(Key key) {
        log.atInfo().addKeyValue("event", "stream.key_loaded").addKeyValue("keyPairId", key.keyPairId())
                .log("stream.key_loaded");
    }

    private void refused(String reason) {
        log.atWarn().addKeyValue("event", "stream.key_refused").addKeyValue("reason", reason)
                .addKeyValue("keyPairId", key.keyPairId())
                .log("stream.key_refused: the key in use stays");
    }
}
