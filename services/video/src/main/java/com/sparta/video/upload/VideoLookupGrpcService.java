package com.sparta.video.upload;

import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.video.v1.HasActiveUploadResponse;
import com.sparta.contracts.video.v1.VideoLookupServiceGrpc;
import com.sparta.contracts.video.v1.VideoStatus;
import com.sparta.contracts.video.v1.VideoSummary;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.myvideos.ListSettings;
import com.sparta.video.processing.ProcessingStore;
import com.sparta.video.processing.ProcessingStore.Summary;

import io.grpc.stub.StreamObserver;

/**
 * VideoLookupService (contracts/proto/sparta/video/v1/video.proto). Only the mesh's callers reach it: graphql, chat,
 * engagement and account (deploy/platform/allowed-calls.yaml, PLT-11).
 *
 * <ul>
 *   <li>HasActiveUpload (VID-02, FR-UP-20): id is the vendor's user id; active while an uploads row exists for them,
 *       with its upload_id. Account asks it before a logout or a password change (deadline 1 s, it fails open). An id
 *       that is not a UUID is INVALID_ARGUMENT FIELD_INVALID; a down database UNAVAILABLE SERVICE_UNAVAILABLE.</li>
 *   <li>GetVideoSummary (VID-20, FR-GR-05, CR-04): Chat asks before adding a video to a room and adds only an
 *       AVAILABLE one (deadline 1 s, it fails closed). Read from the database each time, at most 500 ms (D185 a);
 *       the thumbnail's full URL, "" while there is no card image. An unknown id, one that is no UUID (D184 a) and an
 *       UPLOAD_ENDED upload, which never became a video and isn't in the proto's statuses (D183 a), are NOT_FOUND.
 *       No user metadata: the mesh lets only its callers in.</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class VideoLookupGrpcService extends VideoLookupServiceGrpc.VideoLookupServiceImplBase {

    static final String UPLOAD_ENDED = "UPLOAD_ENDED";

    private final UploadStore store;
    private final ProcessingStore videos;
    private final ListSettings.Media media;

    public VideoLookupGrpcService(UploadStore store, ProcessingStore videos, ListSettings settings) {
        this.store = store;
        this.videos = videos;
        this.media = settings.media();
    }

    @Override
    public void getVideoSummary(IdRequest request, StreamObserver<VideoSummary> reply) {
        UUID videoId;
        try {
            videoId = UUID.fromString(request.getId());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.NOT_FOUND);   // no id is no video
        }
        Summary video = videos.summary(videoId).filter(v -> !UPLOAD_ENDED.equals(v.status()))
                .orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
        reply.onNext(VideoSummary.newBuilder().setId(video.id().toString()).setVendorId(video.vendorId().toString())
                .setStatus(VideoStatus.valueOf(video.status())).setTitle(video.title())
                .setThumbnailUrl(media.url(video.thumbnailKey())).setVersion(video.version()).build());
        reply.onCompleted();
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
