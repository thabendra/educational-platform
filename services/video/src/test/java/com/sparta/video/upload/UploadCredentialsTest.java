package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.TestRedis;
import com.sparta.video.upload.UploadCredentials.EndState;

/** The upload credential on Redis (VID-02, A-12, NFR-SE-15). */
@Testcontainers
class UploadCredentialsTest {

    @Container
    static GenericContainer<?> redisContainer = TestRedis.create();

    static StringRedisTemplate redis;
    static UploadCredentials credentials;

    @BeforeAll
    static void connect() {
        redis = TestRedis.template(redisContainer);
        credentials = new UploadCredentials(redis, UploadPropertiesTest.defaults());
    }

    @Test
    void aCredentialIs256RandomBitsAndOnlyItsHashIsStored() {
        UUID videoId = UUID.randomUUID();
        UUID uploadId = UUID.randomUUID();
        UUID vendorId = UUID.randomUUID();
        Instant created = Instant.parse("2026-12-31T10:00:00.123Z");
        UploadCredentials.Issued issued = credentials.issue(videoId, uploadId, vendorId, created);

        assertThat(issued.credential()).hasSize(43).matches("[A-Za-z0-9_-]{43}");
        assertThat(issued.hash()).isEqualTo(UploadCredentials.hash(issued.credential())).matches("[0-9a-f]{64}");
        assertThat(redis.hasKey("upcred:{" + issued.credential() + "}")).isFalse();
        Map<Object, Object> stored = redis.opsForHash().entries(UploadCredentials.key(issued.hash()));
        assertThat(stored).containsExactlyInAnyOrderEntriesOf(Map.of("videoId", videoId.toString(), "uploadId",
                uploadId.toString(), "vendorId", vendorId.toString(), "createdAt", "1798711200123"));
        assertThat(redis.getExpire(UploadCredentials.key(issued.hash()), TimeUnit.MILLISECONDS))
                .isBetween(899_000L, 900_000L);   // credential-idle-sec
        assertThat(issued.toString()).doesNotContain(issued.credential()).contains("<hidden>");
    }

    @Test
    void eachCredentialIsNew() {
        UUID id = UUID.randomUUID();
        var first = credentials.issue(id, id, id, Instant.now());
        var second = credentials.issue(id, id, id, Instant.now());
        assertThat(first.credential()).isNotEqualTo(second.credential());
        assertThat(first.hash()).isNotEqualTo(second.hash());
    }

    @Test
    void theHashIsTheKnownSha256() {
        assertThat(UploadCredentials.hash("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(UploadCredentials.key("ab12")).isEqualTo("upcred:{ab12}");
    }

    private static void invalid(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(SpartaException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.UPLOAD_CREDENTIAL_INVALID));
    }

    private static long ttl(UploadCredentials.Issued issued) {
        return redis.getExpire(UploadCredentials.key(issued.hash()), TimeUnit.MILLISECONDS);
    }

    @Test
    void touchChecksTheUploadAndExtendsTheIdleLife() {
        UUID videoId = UUID.randomUUID();
        UUID uploadId = UUID.randomUUID();
        UUID vendorId = UUID.randomUUID();
        Instant created = Instant.now();
        var issued = credentials.issue(videoId, uploadId, vendorId, created);
        redis.expire(UploadCredentials.key(issued.hash()), Duration.ofSeconds(100));

        assertThat(credentials.touch(issued.credential(), uploadId, false, created.plusSeconds(60)))
                .isEqualTo(new UploadCredentials.Valid(videoId, vendorId));
        assertThat(ttl(issued)).as("GET doesn't extend").isLessThanOrEqualTo(100_000L);
        credentials.touch(issued.credential(), uploadId, true, created.plusSeconds(60));
        assertThat(ttl(issued)).as("a part-URL request does: 900 s again").isBetween(899_000L, 900_000L);

        invalid(() -> credentials.touch(issued.credential(), UUID.randomUUID(), true, created));   // AC-3
        invalid(() -> credentials.touch(null, uploadId, true, created));
        invalid(() -> credentials.touch("short", uploadId, true, created));
        invalid(() -> credentials.touch("x".repeat(43), uploadId, true, created));                // not stored
    }

    @Test
    void touchCanSetAnotherLife_neverPastTheLongest() {   // D138 a
        UUID id = UUID.randomUUID();
        Instant created = Instant.now();
        var issued = credentials.issue(id, id, id, created);
        credentials.touch(issued.credential(), id, Duration.ofMinutes(20), created);
        assertThat(ttl(issued)).isBetween(1_199_000L, 1_200_000L);
        credentials.touch(issued.credential(), id, Duration.ofMinutes(20), created.plus(Duration.ofHours(24))
                .minusSeconds(60));
        assertThat(ttl(issued)).isBetween(59_000L, 60_000L);
        credentials.touch(issued.credential(), id, (Duration) null, created);
        assertThat(ttl(issued)).as("null leaves it").isBetween(59_000L, 60_000L);
    }

    @Test
    void neverPastItsLongestLife() {
        UUID id = UUID.randomUUID();
        Instant created = Instant.now();
        var issued = credentials.issue(id, id, id, created);
        // 10 minutes before the 24 h: extended only to what is left.
        credentials.touch(issued.credential(), id, true, created.plus(Duration.ofHours(24)).minusSeconds(600));
        assertThat(ttl(issued)).isBetween(599_000L, 600_000L);
        // AC-2: 24 h old → refused, and deleted.
        invalid(() -> credentials.touch(issued.credential(), id, true, created.plus(Duration.ofHours(24))));
        assertThat(redis.hasKey(UploadCredentials.key(issued.hash()))).isFalse();
    }

    @Test
    void anEndedCredentialOnlyHearsTheResultAgain() {
        UUID videoId = UUID.randomUUID();
        UUID uploadId = UUID.randomUUID();
        UUID vendorId = UUID.randomUUID();
        var issued = credentials.issue(videoId, uploadId, vendorId, Instant.now());

        assertThat(credentials.end(issued.hash(), EndState.COMPLETED)).isTrue();
        assertThat(ttl(issued)).as("ended-credential-ttl-sec").isBetween(599_000L, 600_000L);
        assertThat(credentials.end(issued.hash(), EndState.CANCELLED)).as("the first end stays").isFalse();
        redis.expire(UploadCredentials.key(issued.hash()), Duration.ofSeconds(100));
        assertThat(credentials.touch(issued.credential(), uploadId, true, Instant.now()))
                .isEqualTo(new UploadCredentials.Ended(videoId, vendorId, EndState.COMPLETED));
        assertThat(ttl(issued)).as("never extended").isLessThanOrEqualTo(100_000L);
        invalid(() -> credentials.touch(issued.credential(), UUID.randomUUID(), true, Instant.now()));
        assertThat(credentials.end(UploadCredentials.hash("gone"), EndState.ENDED)).isFalse();
        assertThat(redis.hasKey(UploadCredentials.key(UploadCredentials.hash("gone")))).isFalse();
    }

    @Test
    void deleteRemovesItAtOnce() {
        UUID id = UUID.randomUUID();
        var issued = credentials.issue(id, id, id, Instant.now());
        credentials.delete(issued.hash());
        assertThat(redis.hasKey(UploadCredentials.key(issued.hash()))).isFalse();
    }
}
