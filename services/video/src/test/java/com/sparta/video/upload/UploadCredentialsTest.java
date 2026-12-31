package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;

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

import com.sparta.video.TestRedis;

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

    @Test
    void deleteRemovesItAtOnce() {
        UUID id = UUID.randomUUID();
        var issued = credentials.issue(id, id, id, Instant.now());
        credentials.delete(issued.hash());
        assertThat(redis.hasKey(UploadCredentials.key(issued.hash()))).isFalse();
    }
}
