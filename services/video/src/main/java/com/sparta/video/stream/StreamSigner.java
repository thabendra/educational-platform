package com.sparta.video.stream;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import com.sparta.video.myvideos.ListSettings;

import software.amazon.awssdk.services.cloudfront.CloudFrontUtilities;
import software.amazon.awssdk.services.cloudfront.cookie.CookiesForCustomPolicy;

/**
 * The stream access of one video (VID-10, §8.11, CR-13, A-35): a CloudFront custom policy for
 * {@code <video.media.base-url>/streams/{videoId}/*} that ends video.stream.cookie-ttl-sec from now, signed with
 * {@link StreamKey} by the AWS SDK (RSA-SHA1 and CloudFront's URL-safe base64, D152 a), as three cookies:
 * CloudFront-Policy, CloudFront-Signature and CloudFront-Key-Pair-Id, each with Domain (video.stream.cookie-domain,
 * none when empty), Path = the base's path + /streams/{videoId}/, Secure, HttpOnly, SameSite=Strict and Max-Age = the
 * life (D154 a). One cookie set covers every segment of the video; the CDN checks it with no call to Video.
 *
 * <p>The checks (who may watch, the status) are the caller's: this only signs. The signature is never logged.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class StreamSigner {

    public static final String POLICY = "CloudFront-Policy";
    public static final String SIGNATURE = "CloudFront-Signature";
    public static final String KEY_PAIR_ID = "CloudFront-Key-Pair-Id";

    /** What the player gets: the manifests, the cookies and when to ask again. */
    public record Access(String hls, String dash, List<ResponseCookie> cookies, int expiresInSec, int renewAfterSec) {
        @Override
        public String toString() {
            return "Access[hls=" + hls + ", dash=" + dash + ", cookies=hidden]";
        }
    }

    private static final CloudFrontUtilities CLOUDFRONT = CloudFrontUtilities.create();

    private final StreamKey key;
    private final StreamSettings.Stream settings;
    private final ListSettings.Media media;
    private final Clock clock;

    public StreamSigner(StreamKey key, StreamSettings settings, ListSettings list, ObjectProvider<Clock> clock) {
        this.key = key;
        this.settings = settings.stream();
        this.media = list.media();
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /** Signs a fresh access to {@code videoId}'s streams. */
    public Access access(UUID videoId) {
        String streams = media.baseUrl() + "/streams/" + videoId + "/";
        StreamKey.Key signing = key.current();
        Instant expires = clock.instant().plusSeconds(settings.cookieTtlSec());
        CookiesForCustomPolicy signed = CLOUDFRONT.getCookiesForCustomPolicy(request -> request
                .resourceUrl(streams + "*")
                .resourceUrlPattern(streams + "*")
                .keyPairId(signing.keyPairId())
                .privateKey(signing.privateKey())
                .expirationDate(expires));
        String path = URI.create(media.baseUrl()).getRawPath() + "/streams/" + videoId + "/";
        List<ResponseCookie> cookies = List.of(
                cookie(POLICY, value(signed.policyHeaderValue()), path),
                cookie(SIGNATURE, value(signed.signatureHeaderValue()), path),
                cookie(KEY_PAIR_ID, value(signed.keyPairIdHeaderValue()), path));
        return new Access(streams + "master.m3u8", streams + "manifest.mpd", cookies, settings.cookieTtlSec(),
                settings.renewAfterSec());
    }

    private ResponseCookie cookie(String name, String value, String path) {
        return ResponseCookie.from(name, value).domain(settings.cookieDomain()).path(path).secure(true).httpOnly(true)
                .sameSite("Strict").maxAge(Duration.ofSeconds(settings.cookieTtlSec())).build();
    }

    /** The value of the SDK's "Name=value". */
    static String value(String headerValue) {
        return headerValue.substring(headerValue.indexOf('=') + 1);
    }
}
