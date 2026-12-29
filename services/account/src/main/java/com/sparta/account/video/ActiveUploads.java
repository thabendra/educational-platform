package com.sparta.account.video;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.video.v1.VideoLookupServiceGrpc;
import com.sparta.platform.grpc.client.GrpcClients;

import io.grpc.StatusRuntimeException;

/**
 * Whether a vendor has an upload running: Video's VideoLookupService/HasActiveUpload (FR-UP-20, §4.3 call 5), with the
 * policy of contracts/proto/client-policies.yaml for caller account (1 s, 2 tries, the breaker of video).
 *
 * <p>FAIL_OPEN (decision D22 a): any failure, an outage, a timeout, an open breaker or any other error, counts as "no
 * upload", with a WARN log. It is a convenience guard for the vendor, not a security check: the upload keeps running on
 * its own credential (A-12), and a broken Video must never keep anyone in their session.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ActiveUploads {

    private static final Logger log = LoggerFactory.getLogger(ActiveUploads.class);

    private final VideoLookupServiceGrpc.VideoLookupServiceBlockingStub video;

    public ActiveUploads(GrpcClients clients) {
        this.video = clients.get(VideoLookupServiceGrpc.VideoLookupServiceBlockingStub.class);
    }

    /** True only when Video answers that this vendor has an upload in UPLOADING. */
    public boolean uploading(UUID vendorId) {
        try {
            return video.hasActiveUpload(IdRequest.newBuilder().setId(vendorId.toString()).build()).getActive();
        } catch (StatusRuntimeException e) {
            log.atWarn().addKeyValue("event", "upload_check.failed_open").addKeyValue("vendorId", vendorId)
                    .addKeyValue("grpcStatus", e.getStatus().getCode().name()).log("upload_check.failed_open");
            return false;
        }
    }
}
