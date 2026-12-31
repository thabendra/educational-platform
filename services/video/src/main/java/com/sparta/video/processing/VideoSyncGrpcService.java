package com.sparta.video.processing;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.google.protobuf.Timestamp;
import com.sparta.contracts.common.v1.SyncPageRequest;
import com.sparta.contracts.video.v1.VideoStatus;
import com.sparta.contracts.video.v1.VideoSyncItem;
import com.sparta.contracts.video.v1.VideoSyncPage;
import com.sparta.contracts.video.v1.VideoSyncServiceGrpc;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.processing.ProcessingStore.SyncRow;

import io.grpc.stub.StreamObserver;

/**
 * VideoSyncService/ListVideosForSync (contracts/proto/sparta/video/v1/video.proto, VID-07): the pages the resync jobs
 * of Engagement and Chat rebuild their video copies from (PLT-06). The mesh lets only Video's gRPC callers in (PLT-11).
 * Only AVAILABLE and DELETED videos, in id order: a copy holds the published ones and learns which were deleted.
 *
 * <p>Paged as Account's (decision D15 a): page_size 0 (unset) or less is 500, above 1000 is 1000; next_after_id is set
 * while a page is full. An after_id that is not a UUID is INVALID_ARGUMENT FIELD_INVALID; a down database is
 * UNAVAILABLE (the platform's handler), and the job tries again later.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class VideoSyncGrpcService extends VideoSyncServiceGrpc.VideoSyncServiceImplBase {

    static final int DEFAULT_PAGE = 500;
    static final int MAX_PAGE = 1000;

    /** Below every UUIDv7 (Ids.newId), so an empty after_id starts at the first video. */
    private static final UUID START = new UUID(0, 0);

    private final ProcessingStore store;

    public VideoSyncGrpcService(ProcessingStore store) {
        this.store = store;
    }

    @Override
    public void listVideosForSync(SyncPageRequest request, StreamObserver<VideoSyncPage> reply) {
        int size = pageSize(request.getPageSize());
        List<SyncRow> page = store.syncPage(after(request.getAfterId()), size);
        VideoSyncPage.Builder answer = VideoSyncPage.newBuilder();
        page.forEach(row -> answer.addItems(item(row)));
        if (page.size() == size) {
            answer.setNextAfterId(page.getLast().videoId().toString());
        }
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    static int pageSize(int asked) {
        return asked <= 0 ? DEFAULT_PAGE : Math.min(asked, MAX_PAGE);
    }

    private static UUID after(String afterId) {
        if (afterId.isEmpty()) {
            return START;
        }
        try {
            return UUID.fromString(afterId);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "after_id");
        }
    }

    static VideoSyncItem item(SyncRow row) {
        VideoSyncItem.Builder item = VideoSyncItem.newBuilder()
                .setVideoId(row.videoId().toString())
                .setVendorId(row.vendorId().toString())
                .setStatus(VideoStatus.valueOf(row.status()))
                .setTitle(row.title())
                .setChannelNameVersion(row.channelNameVersion())
                .setVersion(row.version());
        if (row.thumbKey() != null) {
            item.setThumbKey(row.thumbKey());
        }
        if (row.channelName() != null) {
            item.setChannelName(row.channelName());
        }
        if (row.publishedAt() != null) {
            item.setPublishedAt(Timestamp.newBuilder().setSeconds(row.publishedAt().getEpochSecond())
                    .setNanos(row.publishedAt().getNano()));
        }
        return item.build();
    }
}
