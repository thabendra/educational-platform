package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** meta.json, the DONE fields of the done marker: written by WRK-03, read for the result (WRK-06). */
class StreamMetaTest {

    static final UUID VIDEO = UUID.fromString("0190a5f2-7c3e-7b1a-9d4e-2f6a8b0c1d2e");

    static StreamMeta meta() {
        return new StreamMeta(List.of(1080, 720, 480, 360, 240), 3600, 1920, 1080,
                "streams/" + VIDEO + "/master.m3u8", "streams/" + VIDEO + "/manifest.mpd",
                "thumbnails/" + VIDEO + "/1.jpg");
    }

    @Test
    void whatIsWrittenIsReadBack() {
        assertThat(StreamMeta.read(meta().json())).isEqualTo(meta());
    }

    @Test
    void itIsWrittenWithTheResultsFieldNames() {
        assertThat(meta().json()).isEqualTo("{\"qualities\":[1080,720,480,360,240],\"durationSec\":3600,"
                + "\"width\":1920,\"height\":1080,\"hlsManifestKey\":\"streams/" + VIDEO + "/master.m3u8\","
                + "\"dashManifestKey\":\"streams/" + VIDEO + "/manifest.mpd\",\"thumbnailKey\":\"thumbnails/" + VIDEO
                + "/1.jpg\"}");
    }

    @Test
    void aFieldItDoesNotKnowIsIgnored() {
        String json = meta().json().replace("{\"qualities\"", "{\"encoder\":\"x264\",\"qualities\"");

        assertThat(StreamMeta.read(json)).isEqualTo(meta());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "\"qualities\":[1080,720,480,360,240],||                  meta.json needs qualities, each a positive height",
        "\"qualities\":[1080,720,480,360,240]|\"qualities\":[]|  meta.json needs qualities, each a positive height",
        "\"qualities\":[1080,720,480,360,240]|\"qualities\":[0]| meta.json needs qualities, each a positive height",
        "\"durationSec\":3600,||                                  meta.json needs durationSec, 0 or more",
        "\"durationSec\":3600|\"durationSec\":-1|                meta.json needs durationSec, 0 or more",
        "\"width\":1920,||                                        meta.json needs width, a positive number",
        "\"height\":1080|\"height\":0|                           meta.json needs height, a positive number",
        "\"thumbnailKey\"|\"thumbnailKeys\"|                     meta.json needs thumbnailKey",
        "\"hlsManifestKey\":\"streams/|\"hlsManifestKey\":\"\",\"x\":\"| meta.json needs hlsManifestKey",
    })
    void aMissingOrWrongFieldIsNamed(String cut, String put, String message) {
        String json = meta().json().replace(cut, put == null ? "" : put);

        assertThatThrownBy(() -> StreamMeta.read(json)).isInstanceOf(IllegalStateException.class)
                .hasMessage(message);
    }

    @Test
    void textThatIsNotItsJsonIsRefusedWithoutQuotingIt() {
        for (String json : new String[] {"not json", "[1,2]", "{\"width\":\"secret-value\"}"}) {
            assertThatThrownBy(() -> StreamMeta.read(json)).isInstanceOf(IllegalStateException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("secret-value").startsWith("meta.json"));
        }
    }

    @Test
    void emptyTextIsRefused() {
        assertThatThrownBy(() -> StreamMeta.read("")).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("meta.json");
    }
}
