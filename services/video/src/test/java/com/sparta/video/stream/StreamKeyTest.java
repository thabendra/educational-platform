package com.sparta.video.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.sparta.video.TestStreamKey;
import com.sparta.video.stream.StreamTestSupport.MovingClock;

/** The stream key file: read at start, read again after refresh-sec, never logged (VID-10, D153 a). */
@ExtendWith(OutputCaptureExtension.class)
class StreamKeyTest {

    @TempDir
    Path folder;

    final MovingClock clock = new MovingClock(Instant.parse("2026-12-31T10:00:00Z"));

    StreamKey load(Path file) {
        return new StreamKey(StreamTestSupport.settings(file, "sparta.example"), StreamTestSupport.provider(clock));
    }

    @Test
    void terraformsPkcs1AndPkcs8ReadAsTheSameKey() throws Exception {
        KeyPair pair = TestStreamKey.PAIR;
        StreamKey.Key pkcs1 = StreamKey.parse(TestStreamKey.json("K1", TestStreamKey.pkcs1Pem(pair)));
        StreamKey.Key pkcs8 = StreamKey.parse(TestStreamKey.json("K1", TestStreamKey.pkcs8Pem(pair)));
        assertThat(pkcs1.privateKey().getEncoded()).isEqualTo(pair.getPrivate().getEncoded());
        assertThat(pkcs8.privateKey().getEncoded()).isEqualTo(pair.getPrivate().getEncoded());
        assertThat(pkcs1.keyPairId()).isEqualTo("K1");
        assertThat(pkcs1.toString()).isEqualTo("Key[keyPairId=K1, privateKey=hidden]");
    }

    @Test
    void aFileThatCantBeUsedIsNamedWithoutTheKey() {
        String pem = TestStreamKey.pkcs1Pem(TestStreamKey.PAIR);
        assertThatThrownBy(() -> StreamKey.parse("nope")).hasMessage("not JSON");
        assertThatThrownBy(() -> StreamKey.parse("{\"private-key\": \"x\"}")).hasMessage("key-pair-id is missing");
        assertThatThrownBy(() -> StreamKey.parse(TestStreamKey.json(" ", pem))).hasMessage("key-pair-id is missing");
        assertThatThrownBy(() -> StreamKey.parse("{\"key-pair-id\": \"K\"}")).hasMessage("private-key is missing");
        assertThatThrownBy(() -> StreamKey.parse(TestStreamKey.json("K", "not a pem")))
                .hasMessage("private-key is not an RSA private key in PEM");
        assertThatThrownBy(() -> StreamKey.parse(TestStreamKey.json("K", pem.replace("-----END", "-----XND"))))
                .hasMessage("private-key has no END line");
        assertThatThrownBy(() -> StreamKey.parse(TestStreamKey.json("K", fakePem("AAAA"))))
                .hasMessage("private-key is not a valid RSA key");
        assertThatThrownBy(() -> StreamKey.parse(TestStreamKey.json("K", fakePem("@@@"))))
                .hasMessage("private-key is not base64");
    }

    /** A PKCS#8 PEM around {@code body}, built in pieces so the source holds no key markers (gitleaks). */
    static String fakePem(String body) {
        String label = "PRIVATE" + " KEY-----";
        return "-----BEGIN " + label + "\n" + body + "\n-----END " + label;
    }

    @Test
    void videoRefusesToStartWithoutAValidKey() {
        assertThatThrownBy(() -> load(folder.resolve("missing.json")))
                .hasMessageContaining("Video can't start: the stream key file").hasMessageContaining("can't be read");
        Path broken = TestStreamKey.write(folder, "K", "not a pem");
        assertThatThrownBy(() -> load(broken))
                .hasMessage("Video can't start: the stream key file is invalid: private-key is not an RSA private key"
                        + " in PEM");
    }

    @Test
    void aRotatedKeyIsUsedAfterRefreshSec_aBrokenOneIsRefused(CapturedOutput output) throws Exception {
        Path file = TestStreamKey.write(folder, "K1", TestStreamKey.pkcs1Pem(TestStreamKey.PAIR));
        StreamKey key = load(file);
        assertThat(key.current().keyPairId()).isEqualTo("K1");

        KeyPair next = TestStreamKey.newPair();
        Files.writeString(file, TestStreamKey.json("K2", TestStreamKey.pkcs1Pem(next)), StandardCharsets.UTF_8);
        clock.plusSeconds(299);
        assertThat(key.current().keyPairId()).as("not yet read again").isEqualTo("K1");
        clock.plusSeconds(1);
        assertThat(key.current().keyPairId()).isEqualTo("K2");
        assertThat(key.current().privateKey().getEncoded()).isEqualTo(next.getPrivate().getEncoded());

        Files.writeString(file, "{\"key-pair-id\": \"K3\"}", StandardCharsets.UTF_8);
        clock.plusSeconds(300);
        assertThat(key.current().keyPairId()).as("the key in use stays").isEqualTo("K2");
        Files.delete(file);
        clock.plusSeconds(300);
        assertThat(key.current().keyPairId()).isEqualTo("K2");

        assertThat(output.getAll()).contains("stream.key_loaded", "stream.key_refused")
                .doesNotContain(Base64.getEncoder().encodeToString(next.getPrivate().getEncoded()).substring(0, 40))
                .doesNotContain(TestStreamKey.pkcs1Pem(next).lines().skip(1).findFirst().orElseThrow());
    }
}
