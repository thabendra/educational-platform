package com.sparta.video.watch;

import java.util.List;
import java.util.Locale;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.stream.StreamSigner;
import com.sparta.video.watch.WatchAccess.Allowed;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * POST /v1/videos/{videoId}/stream-access (contracts/openapi/video-api.yaml getStreamAccess, VID-10, §8.11, A-35): the
 * checks of {@link WatchAccess}, then three CloudFront cookies valid 60 s for this video's streams and
 * {@code StreamAccess {manifests {hls, dash}, expiresInSec, renewAfterSec, qualities}}. The player calls again every
 * renewAfterSec, so each renewal checks everything again. The gateway gives this route CORS with credentials and the
 * limit of 10 a minute per user per video (GW-02, GW-03).
 *
 * <p>Metric {@code video_stream_access_total{result}}: granted, unavailable, not_found, forbidden, unauthenticated.
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class StreamAccessController {

    static final String METRIC = "video.stream.access";

    /** The reply's body. */
    public record StreamAccess(Manifests manifests, int expiresInSec, int renewAfterSec, List<Integer> qualities) {
    }

    public record Manifests(String hls, String dash) {
    }

    private final WatchAccess access;
    private final StreamSigner signer;
    private final StreamViewers viewers;
    private final MeterRegistry meters;

    public StreamAccessController(WatchAccess access, StreamSigner signer, StreamViewers viewers,
            MeterRegistry meters) {
        this.access = access;
        this.signer = signer;
        this.viewers = viewers;
        this.meters = meters;
    }

    @PostMapping("/v1/videos/{videoId}/stream-access")
    public ResponseEntity<StreamAccess> getStreamAccess(@RequestHeader(name = "X-User-Id", required = false)
            String userId, @RequestHeader(name = "X-Role", required = false) String role,
            @PathVariable String videoId) {
        Allowed allowed;
        try {
            allowed = access.check(userId, role, videoId);
        } catch (SpartaException e) {
            count(e.code().name().equals("VIDEO_UNAVAILABLE") ? "unavailable" : e.code().name());
            throw e;
        }
        StreamSigner.Access signed = signer.access(allowed.video().id());
        viewers.accessed(allowed.userId(), allowed.video().id(), allowed.video().durationSec());
        count("granted");
        HttpHeaders headers = new HttpHeaders();
        for (ResponseCookie cookie : signed.cookies()) {
            headers.add(HttpHeaders.SET_COOKIE, cookie.toString());
        }
        return ResponseEntity.ok().headers(headers).body(new StreamAccess(new Manifests(signed.hls(), signed.dash()),
                signed.expiresInSec(), signed.renewAfterSec(), allowed.video().qualities()));
    }

    private void count(String result) {
        meters.counter(METRIC, "result", result.toLowerCase(Locale.ROOT)).increment();
    }
}
