package com.sparta.worker.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/** The header mapping of WRK-05: each stream file's type, a year in every cache, and no other kind of file. */
class UploadHeadersTest {

    @Test
    void eachStreamFileGetsItsType() {
        assertThat(ObjectHeaders.contentType(Path.of("v720", "seg_00001.m4s"))).isEqualTo("video/mp4");
        assertThat(ObjectHeaders.contentType(Path.of("audio", "init.mp4"))).isEqualTo("video/mp4");
        assertThat(ObjectHeaders.contentType(Path.of("v720", "index.m3u8")))
                .isEqualTo("application/vnd.apple.mpegurl");
        assertThat(ObjectHeaders.contentType(Path.of("master.m3u8"))).isEqualTo("application/vnd.apple.mpegurl");
        assertThat(ObjectHeaders.contentType(Path.of("manifest.mpd"))).isEqualTo("application/dash+xml");
        assertThat(ObjectHeaders.contentType(Path.of("meta.json"))).isEqualTo("application/json");
        assertThat(ObjectHeaders.contentType(Path.of("SEG_00002.M4S"))).isEqualTo("video/mp4");
    }

    @Test
    void anyOtherFileIsRefused() {
        for (String name : new String[] {"seg_00001.ts", "notes.txt", "ffmpeg2pass-0.log", "seg.m4s.tmp", "m4s",
            "init."}) {
            assertThatThrownBy(() -> ObjectHeaders.contentType(Path.of(name)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(name);
        }
    }

    @Test
    void theRequestKeepsItsKeyAndGetsBothHeaders() {
        PutObjectRequest request = PutObjectRequest.builder().bucket("sparta-media").key("streams/v1/v720/init.mp4")
                .build();

        PutObjectRequest withHeaders = ObjectHeaders.withHeaders(request, Path.of("init.mp4"));

        assertThat(withHeaders.bucket()).isEqualTo("sparta-media");
        assertThat(withHeaders.key()).isEqualTo("streams/v1/v720/init.mp4");
        assertThat(withHeaders.contentType()).isEqualTo("video/mp4");
        assertThat(withHeaders.cacheControl()).isEqualTo("public, max-age=31536000, immutable");
    }
}
