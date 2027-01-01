package com.sparta.video.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;

import com.jayway.jsonpath.JsonPath;
import com.sparta.video.TestStreamKey;
import com.sparta.video.myvideos.ListSettings;
import com.sparta.video.stream.StreamTestSupport.MovingClock;

/**
 * The signed stream access (VID-10, AC-1, AC-2): the policy as CloudFront reads it, its signature checked with the
 * public key, and the three cookies' attributes.
 */
class StreamSignerTest {

    static final Instant NOW = Instant.parse("2026-12-31T10:00:00Z");
    static final UUID VIDEO = UUID.fromString("0190a1b2-0000-7000-8000-000000000001");

    static StreamSigner signer(String baseUrl, String domain) {
        MovingClock clock = new MovingClock(NOW);
        StreamSettings settings = StreamTestSupport.settings(TestStreamKey.file(), domain);
        ListSettings list = new ListSettings(new ListSettings.MyVideos(20), new ListSettings.Search(10, 3),
                new ListSettings.Media(baseUrl), new ListSettings.Dashboard(5),
                new ListSettings.AdminList(20));
        return new StreamSigner(new StreamKey(settings, StreamTestSupport.provider(clock)), settings, list,
                StreamTestSupport.provider(clock));
    }

    /** CloudFront's URL-safe base64: - for +, _ for =, ~ for /. */
    static byte[] cloudFrontDecode(String value) {
        return Base64.getDecoder().decode(value.replace('-', '+').replace('_', '=').replace('~', '/'));
    }

    static ResponseCookie cookie(List<ResponseCookie> cookies, String name) {
        return cookies.stream().filter(c -> c.getName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void ac2_thePolicyIsSignedForThisVideosStreams_60sAhead() throws Exception {
        StreamSigner.Access access = signer("https://media.sparta.example", "sparta.example").access(VIDEO);
        String policy = new String(cloudFrontDecode(cookie(access.cookies(), StreamSigner.POLICY).getValue()),
                StandardCharsets.UTF_8);
        assertThat(JsonPath.<String>read(policy, "$.Statement[0].Resource"))
                .isEqualTo("https://media.sparta.example/streams/" + VIDEO + "/*");
        assertThat(JsonPath.<Number>read(policy, "$.Statement[0].Condition.DateLessThan['AWS:EpochTime']")
                .longValue()).isEqualTo(NOW.getEpochSecond() + 60);

        Signature check = Signature.getInstance("SHA1withRSA");
        check.initVerify(TestStreamKey.PAIR.getPublic());
        check.update(policy.getBytes(StandardCharsets.UTF_8));
        assertThat(check.verify(cloudFrontDecode(cookie(access.cookies(), StreamSigner.SIGNATURE).getValue())))
                .as("the signature checks out with the public key CloudFront holds").isTrue();
        assertThat(cookie(access.cookies(), StreamSigner.KEY_PAIR_ID).getValue()).isEqualTo(TestStreamKey.KEY_PAIR_ID);

        Signature other = Signature.getInstance("SHA1withRSA");
        other.initVerify(TestStreamKey.newPair().getPublic());
        other.update(policy.getBytes(StandardCharsets.UTF_8));
        assertThat(other.verify(cloudFrontDecode(cookie(access.cookies(), StreamSigner.SIGNATURE).getValue())))
                .as("not with another key").isFalse();
    }

    @Test
    void ac1_threeCookiesForThisVideosPathOnly_andTheManifests() {
        StreamSigner.Access access = signer("https://media.sparta.example", "sparta.example").access(VIDEO);
        assertThat(access.cookies()).extracting(ResponseCookie::getName).containsExactly(StreamSigner.POLICY,
                StreamSigner.SIGNATURE, StreamSigner.KEY_PAIR_ID);
        for (ResponseCookie cookie : access.cookies()) {
            assertThat(cookie.toString()).startsWith(cookie.getName() + "=")
                    .contains("; Path=/streams/" + VIDEO + "/", "; Domain=sparta.example", "; Max-Age=60", "; Secure",
                            "; HttpOnly", "; SameSite=Strict");
            assertThat(cookie.getValue()).doesNotContain(";", " ", ",", "=");
        }
        assertThat(access.hls()).isEqualTo("https://media.sparta.example/streams/" + VIDEO + "/master.m3u8");
        assertThat(access.dash()).isEqualTo("https://media.sparta.example/streams/" + VIDEO + "/manifest.mpd");
        assertThat(access.expiresInSec()).isEqualTo(60);
        assertThat(access.renewAfterSec()).isEqualTo(40);
        assertThat(access.toString()).doesNotContain(cookie(access.cookies(), StreamSigner.SIGNATURE).getValue());
        int size = access.cookies().stream().mapToInt(c -> c.getName().length() + 1 + c.getValue().length() + 2).sum();
        assertThat(size).as("what each segment request carries (NFR-SE-14: under 1 KB)").isLessThan(1024);
    }

    @Test
    void locallyThereIsNoDomain_andThePathFollowsTheBucket() {
        StreamSigner.Access access = signer("http://localhost:4566/sparta-media", "").access(VIDEO);
        ResponseCookie policy = cookie(access.cookies(), StreamSigner.POLICY);
        assertThat(policy.getDomain()).isNull();
        assertThat(policy.getPath()).isEqualTo("/sparta-media/streams/" + VIDEO + "/");
        assertThat(access.hls()).isEqualTo("http://localhost:4566/sparta-media/streams/" + VIDEO + "/master.m3u8");
        assertThat(StreamSigner.value("CloudFront-Policy=abc")).isEqualTo("abc");
    }
}
