package com.sparta.video.upload;

import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.video.v1.HasActiveUploadResponse;
import com.sparta.contracts.video.v1.VideoLookupServiceGrpc;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.grpc.stub.StreamObserver;

/**
 * VideoLookupService (contracts/proto/sparta/video/v1/video.proto). Only the mesh's callers reach it: graphql, chat,
 * engagement and account (deploy/platform/allowed-calls.yaml, PLT-11).
 *
 * <ul>
 *   <li>HasActiveUpload (VID-02, FR-UP-20): id is the vendor's user id; active while an uploads row exists for them,
 *       with its upload_id. Account asks it before a logout or a password change (deadline 1 s, it fails open). An id
 *       that is not a UUID is INVALID_ARGUMENT FIELD_INVALID; a down database UNAVAILABLE SERVICE_UNAVAILABLE.</li>
 *   <li>GetVideoSummary: VID-20; until then UNIMPLEMENTED.</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class VideoLookupGrpcService extends VideoLookupServiceGrpc.VideoLookupServiceImplBase {

    private final UploadStore store;

    public VideoLookupGrpcService(UploadStore store) {
        this.store = store;
    }

    @Override
    public void hasActiveUpload(IdRequest request, StreamObserver<HasActiveUploadResponse> reply) {
        UUID vendorId;
        try {
            vendorId = UUID.fromString(request.getId());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "id");
        }
        Optional<UUID> upload = store.activeUpload(vendorId);
        HasActiveUploadResponse.Builder answer = HasActiveUploadResponse.newBuilder().setActive(upload.isPresent());
        upload.ifPresent(id -> answer.setUploadId(id.toString()));
        reply.onNext(answer.build());
        reply.onCompleted();
    }
}
