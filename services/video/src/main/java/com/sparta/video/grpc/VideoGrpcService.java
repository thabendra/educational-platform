package com.sparta.video.grpc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.google.protobuf.Timestamp;
import com.sparta.contracts.common.v1.OffsetPageInfo;
import com.sparta.contracts.common.v1.OffsetPageRequest;
import com.sparta.contracts.video.v1.MyVideo;
import com.sparta.contracts.video.v1.MyVideoPage;
import com.sparta.contracts.video.v1.MyVideosRequest;
import com.sparta.contracts.video.v1.SuggestionsResponse;
import com.sparta.contracts.video.v1.TextRequest;
import com.sparta.contracts.video.v1.VideoServiceGrpc;
import com.sparta.contracts.video.v1.VideoStatus;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.myvideos.ListSettings;
import com.sparta.video.myvideos.MyVideosStore;
import com.sparta.video.myvideos.MyVideosStore.Row;

import io.grpc.stub.StreamObserver;

/**
 * VideoService (contracts/proto/sparta/video/v1/video.proto), which GraphQL calls for the user it acts for. Each spec
 * adds its methods; the others answer UNIMPLEMENTED until then.
 *
 * <p>VID-08, the vendor's own list (FR-VL-02 to FR-VL-09, CR-09, CR-14, CR-24), VENDOR only:
 * <ul>
 *   <li>ListMyVideos: page 0 (unset) is 1 and page_size 0 is video.my-videos.page-size (20); 1 to 100 rows as asked;
 *       a negative value or more than 100 rows is FIELD_INVALID (D149 a). A page past the end has no items.</li>
 *   <li>The search and the suggestion text are trimmed; at most 100 characters, else FIELD_INVALID. A blank search
 *       lists everything; a blank text suggests nothing (D150 a).</li>
 *   <li>Each row: the card image's unsigned address (none while PREPARING, D148 a), the reason only for REJECTED, the
 *       description always: GraphQL returns it when the query asks (D151 a).</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class VideoGrpcService extends VideoServiceGrpc.VideoServiceImplBase {

    static final int TEXT_MAX = 100;

    private final MyVideosStore myVideos;
    private final ListSettings settings;

    public VideoGrpcService(MyVideosStore myVideos, ListSettings settings) {
        this.myVideos = myVideos;
        this.settings = settings;
    }

    @Override
    public void listMyVideos(MyVideosRequest request, StreamObserver<MyVideoPage> reply) {
        UUID vendor = Callers.vendor();
        String search = text(request.getSearch(), "search");
        OffsetPageRequest asked = request.getPage();
        int page = page(asked.getPage());
        int size = pageSize(asked.getPageSize(), settings.myVideos().pageSize());

        int total = myVideos.count(vendor, search);
        List<Row> rows = myVideos.page(vendor, search, size, (long) (page - 1) * size);
        MyVideoPage.Builder answer = MyVideoPage.newBuilder().setPageInfo(OffsetPageInfo.newBuilder().setPage(page)
                .setPageSize(size).setTotalItems(total).setTotalPages((total + size - 1) / size));
        rows.forEach(row -> answer.addItems(item(row, settings.media())));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    @Override
    public void myVideoSuggestions(TextRequest request, StreamObserver<SuggestionsResponse> reply) {
        UUID vendor = Callers.vendor();
        String text = text(request.getText(), "text");
        SuggestionsResponse.Builder answer = SuggestionsResponse.newBuilder();
        if (text != null) {
            answer.addAllTitles(myVideos.suggestions(vendor, text, settings.search().suggestionsMax()));
        }
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    /** The trimmed text, null when blank; FIELD_INVALID above 100 characters. */
    static String text(String value, String field) {
        String text = value.strip();
        if (text.length() > TEXT_MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, field);
        }
        return text.isEmpty() ? null : text;
    }

    static int page(int asked) {
        if (asked < 0) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "page");
        }
        return Math.max(asked, 1);
    }

    static int pageSize(int asked, int byDefault) {
        if (asked < 0 || asked > ListSettings.MAX_PAGE_SIZE) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "page_size");
        }
        return asked == 0 ? byDefault : asked;
    }

    static MyVideo item(Row row, ListSettings.Media media) {
        VideoStatus status = VideoStatus.valueOf(row.status());
        MyVideo.Builder item = MyVideo.newBuilder()
                .setId(row.id().toString())
                .setTitle(row.title())
                .setThumbnailUrl(status == VideoStatus.PREPARING ? "" : media.url(row.thumbnailKey()))
                .setUploadedAt(timestamp(row.uploadedAt()))
                .setStatus(status)
                .setLikeCount(row.likeCount())
                .setViewCount(row.viewCount())
                .setDescription(row.description());
        if (row.publishedAt() != null) {
            item.setPublishedAt(timestamp(row.publishedAt()));
        }
        if (status == VideoStatus.REJECTED && row.rejectedReason() != null) {
            item.setRejectedReason(row.rejectedReason());
        }
        return item.build();
    }

    private static Timestamp timestamp(Instant time) {
        return Timestamp.newBuilder().setSeconds(time.getEpochSecond()).setNanos(time.getNano()).build();
    }
}
