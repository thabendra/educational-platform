package com.sparta.video.grpc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.google.protobuf.Timestamp;
import com.sparta.contracts.common.v1.Empty;
import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.IdsRequest;
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.common.v1.OffsetPageInfo;
import com.sparta.contracts.common.v1.OffsetPageRequest;
import com.sparta.contracts.common.v1.PageInfo;
import com.sparta.contracts.common.v1.VideoCard;
import com.sparta.contracts.video.v1.Channel;
import com.sparta.contracts.video.v1.HistoryEntry;
import com.sparta.contracts.video.v1.HistoryPage;
import com.sparta.contracts.video.v1.HistoryRequest;
import com.sparta.contracts.video.v1.MyVideo;
import com.sparta.contracts.video.v1.MyVideoPage;
import com.sparta.contracts.video.v1.MyVideosRequest;
import com.sparta.contracts.video.v1.ChannelVideosRequest;
import com.sparta.contracts.video.v1.ChannelsResponse;
import com.sparta.contracts.video.v1.HomeFeed;
import com.sparta.contracts.video.v1.HomeFeedRequest;
import com.sparta.contracts.video.v1.RecordViewRequest;
import com.sparta.contracts.video.v1.SearchRequest;
import com.sparta.contracts.video.v1.SearchResponse;
import com.sparta.contracts.video.v1.SuggestionsResponse;
import com.sparta.contracts.video.v1.TextRequest;
import com.sparta.contracts.video.v1.VideoCardPage;
import com.sparta.contracts.video.v1.VideoCardsResponse;
import com.sparta.contracts.video.v1.RecordViewResponse;
import com.sparta.contracts.video.v1.RemovedCount;
import com.sparta.contracts.video.v1.SavePositionRequest;
import com.sparta.contracts.video.v1.SavePositionResponse;
import com.sparta.contracts.video.v1.SuggestionsResponse;
import com.sparta.contracts.video.v1.TextRequest;
import com.sparta.contracts.video.v1.VideoServiceGrpc;
import com.sparta.contracts.video.v1.ReportedDeleteReason;
import com.sparta.contracts.video.v1.ReportedDeleteReasonPage;
import com.sparta.contracts.video.v1.VendorDashboard;
import com.sparta.contracts.video.v1.VendorStats;
import com.sparta.contracts.video.v1.VendorStatsResponse;
import com.sparta.contracts.video.v1.VideoStatus;
import com.sparta.contracts.video.v1.WatchVideo;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.history.HistoryService;
import com.sparta.video.home.ChannelStore;
import com.sparta.video.home.ChannelStore.ChannelRow;
import com.sparta.video.home.ChannelStore.Stats;
import com.sparta.video.home.FeedStore.Card;
import com.sparta.video.home.HomeService;
import com.sparta.video.home.LatestPage;
import com.sparta.video.history.HistoryStore.Entry;
import com.sparta.video.history.HistoryStore.Resume;
import com.sparta.video.myvideos.ListSettings;
import com.sparta.video.myvideos.MyVideosStore;
import com.sparta.video.myvideos.MyVideosStore.Row;
import com.sparta.video.views.ViewService;
import com.sparta.video.watch.WatchAccess;
import com.sparta.video.watch.WatchAccess.Allowed;
import com.sparta.video.watch.WatchStore;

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
 *
 * <p>VID-10, GetWatchVideo: the rules of {@link WatchAccess} (customers any AVAILABLE video, a vendor their own, the
 * Super Admin none). uploadedAt only for the video's vendor (FR-UP-03, CR-24); resumePositionSec unset and playedSec 0
 * until VID-11; likeCount is Video's copy (GraphQL prefers Engagement's).
 *
 * <p>VID-11, the customer's resume points and History (CUSTOMER only, their own rows): SavePosition, ListHistory,
 * RemoveHistoryEntry, ClearHistory; GetWatchVideo gives a customer their resumePositionSec and playedSec (a vendor
 * none and 0).
 *
 * <p>VID-12, RecordView (CUSTOMER only): {@code counted} true when the report is the window's view.
 *
 * <p>VID-13, home (CUSTOMER only): ListLatest (12 a page, the first one cached) and GetVideoCards (the Liked list's
 * cards, in the order asked). VID-14: GetHomeFeed (From your subscriptions, empty when hidden, and Latest) and
 * ListSubscriptionFeed (See all). VID-15: SearchSuggestions, Search, GetChannel, ListChannelVideos and GetChannels.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class VideoGrpcService extends VideoServiceGrpc.VideoServiceImplBase {

    static final int TEXT_MAX = 100;

    private final MyVideosStore myVideos;
    private final ListSettings settings;
    private final WatchAccess watch;
    private final HistoryService history;
    private final ViewService views;
    private final HomeService home;
    private final ChannelStore channels;
    private final com.sparta.video.delete.DeleteStore deletes;

    public VideoGrpcService(MyVideosStore myVideos, ListSettings settings, WatchAccess watch, HistoryService history,
            ViewService views, HomeService home, ChannelStore channels, com.sparta.video.delete.DeleteStore deletes) {
        this.myVideos = myVideos;
        this.settings = settings;
        this.watch = watch;
        this.history = history;
        this.views = views;
        this.home = home;
        this.channels = channels;
        this.deletes = deletes;
    }

    /**
     * ListReportedDeleteReasons (VID-23, FR-VM-09, FR-DL-03): SUPER_ADMIN only; the reasons vendors chose to report,
     * newest first. Page 0 (unset) is 1 and page_size 0 is video.admin-list.page-size (20, D194 a); a negative value
     * or more than 100 rows is FIELD_INVALID. A page past the end has no items. The reasons are never logged.
     */
    @Override
    public void listReportedDeleteReasons(OffsetPageRequest request, StreamObserver<ReportedDeleteReasonPage> reply) {
        Callers.superAdmin();
        int page = page(request.getPage());
        int size = pageSize(request.getPageSize(), settings.adminList().pageSize());
        com.sparta.video.delete.DeleteStore.ReportedPage found = deletes.reported(size, (long) (page - 1) * size);
        ReportedDeleteReasonPage.Builder answer = ReportedDeleteReasonPage.newBuilder().setPageInfo(OffsetPageInfo
                .newBuilder().setPage(page).setPageSize(size).setTotalItems(found.total())
                .setTotalPages((found.total() + size - 1) / size));
        found.items().forEach(item -> answer.addItems(ReportedDeleteReason.newBuilder().setVendorName(
                item.vendorName()).setVideoTitle(item.title()).setReason(item.reason())
                .setDeletedAt(Timestamp.newBuilder().setSeconds(item.deletedAt().getEpochSecond())
                        .setNanos(item.deletedAt().getNano()))));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    /** The most vendor ids GetVendorStats takes: a Vendors page is 20. */
    static final int STATS_IDS_MAX = 100;

    /**
     * GetVendorStats (VID-21, CR-08, FR-VM-01): the Super Admin's Vendors page, through GraphQL's DataLoader. One item
     * per asked id, in the order asked, duplicates kept; an unknown id or one that is no UUID gets 0 and 0, with the id
     * as sent (D186 a). More than 100 ids: FIELD_INVALID ids. An empty list: an empty reply, no query.
     */
    @Override
    public void getVendorStats(IdsRequest request, StreamObserver<VendorStatsResponse> reply) {
        Callers.superAdmin();
        List<String> ids = request.getIdsList();
        if (ids.size() > STATS_IDS_MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "ids");
        }
        List<UUID> known = ids.stream().map(VideoGrpcService::uuidOrNull).filter(java.util.Objects::nonNull)
                .distinct().toList();
        java.util.Map<UUID, Stats> stats = channels.stats(known);
        VendorStatsResponse.Builder answer = VendorStatsResponse.newBuilder();
        for (String id : ids) {
            UUID vendor = uuidOrNull(id);
            Stats counts = vendor == null ? Stats.NONE : stats.getOrDefault(vendor, Stats.NONE);
            answer.addItems(VendorStats.newBuilder().setVendorId(id).setVideoCount(Math.toIntExact(counts.videos()))
                    .setSubscriberCount(counts.subscribers()));
        }
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    private static UUID uuidOrNull(String id) {
        try {
            return UUID.fromString(id.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public void listLatest(PageRequest request, StreamObserver<VideoCardPage> reply) {
        Callers.customerId();
        reply.onNext(page(home.latest(request.getFirst(), request.getAfter()), settings.media()));
        reply.onCompleted();
    }

    @Override
    public void getHomeFeed(HomeFeedRequest request, StreamObserver<HomeFeed> reply) {
        HomeService.Home feed = home.home(Callers.customerId(), request.getFirst());
        HomeFeed.Builder answer = HomeFeed.newBuilder()
                .setHasMoreSubscriptions(feed.subscriptions().hasMore())
                .setLatest(page(feed.latest(), settings.media()));
        feed.subscriptions().cards().forEach(card -> answer.addSubscriptions(card(card, settings.media())));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    @Override
    public void listSubscriptionFeed(PageRequest request, StreamObserver<VideoCardPage> reply) {
        UUID customer = Callers.customerId();
        reply.onNext(page(home.subscriptionPage(customer, request.getFirst(), request.getAfter()), settings.media()));
        reply.onCompleted();
    }

    @Override
    public void searchSuggestions(TextRequest request, StreamObserver<SuggestionsResponse> reply) {
        Callers.customerId();
        reply.onNext(SuggestionsResponse.newBuilder().addAllTitles(home.suggestions(request.getText())).build());
        reply.onCompleted();
    }

    @Override
    public void search(SearchRequest request, StreamObserver<SearchResponse> reply) {
        Callers.customerId();
        HomeService.Results results = home.search(request.getText(), request.getPage().getFirst(),
                request.getPage().getAfter());
        SearchResponse.Builder answer = SearchResponse.newBuilder().setVideos(page(results.videos(), settings.media()));
        results.channels().forEach(channel -> answer.addChannels(channel(channel, false)));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    @Override
    public void getChannel(IdRequest request, StreamObserver<Channel> reply) {
        Callers.customerId();
        reply.onNext(channel(home.channel(request.getId()), false));
        reply.onCompleted();
    }

    @Override
    public void listChannelVideos(ChannelVideosRequest request, StreamObserver<VideoCardPage> reply) {
        Callers.customerId();
        reply.onNext(page(home.channelVideos(request.getChannelId(), request.getPage().getFirst(),
                request.getPage().getAfter()), settings.media()));
        reply.onCompleted();
    }

    @Override
    public void getChannels(IdsRequest request, StreamObserver<ChannelsResponse> reply) {
        Callers.customerId();
        ChannelsResponse.Builder answer = ChannelsResponse.newBuilder();
        home.channels(request.getIdsList()).forEach(channel -> answer.addItems(channel(channel, true)));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    static Channel channel(ChannelRow row, boolean counted) {
        Channel.Builder answer = Channel.newBuilder().setId(row.id().toString()).setName(row.name())
                .setSubscriberCount(row.subscribers());
        if (counted) {
            answer.setAvailableVideoCount(row.availableVideos());
        }
        return answer.build();
    }

    static VideoCardPage page(LatestPage page, ListSettings.Media media) {
        VideoCardPage.Builder answer = VideoCardPage.newBuilder().setPageInfo(PageInfo.newBuilder()
                .setEndCursor(page.endCursor()).setHasNextPage(page.hasNextPage()));
        page.items().forEach(card -> answer.addItems(card(card, media)));
        return answer.build();
    }

    @Override
    public void getVideoCards(IdsRequest request, StreamObserver<VideoCardsResponse> reply) {
        Callers.customerId();
        VideoCardsResponse.Builder answer = VideoCardsResponse.newBuilder();
        home.cards(request.getIdsList()).forEach(card -> answer.addItems(card(card, settings.media())));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    static VideoCard card(Card card, ListSettings.Media media) {
        VideoCard.Builder answer = VideoCard.newBuilder()
                .setId(card.id().toString())
                .setTitle(card.title())
                .setThumbnailUrl(media.url(card.thumbnailKey()))
                .setChannelId(card.vendorId().toString())
                .setChannelName(card.channelName())
                .setDurationSec(card.durationSec())
                .setViewCount(card.viewCount());
        if (card.publishedAt() != null) {
            answer.setPublishedAt(timestamp(card.publishedAt()));
        }
        return answer.build();
    }

    @Override
    public void recordView(RecordViewRequest request, StreamObserver<RecordViewResponse> reply) {
        boolean counted = views.record(Callers.customerId(), request.getVideoId(), request.getPlayedSec());
        reply.onNext(RecordViewResponse.newBuilder().setCounted(counted).build());
        reply.onCompleted();
    }

    @Override
    public void getWatchVideo(IdRequest request, StreamObserver<WatchVideo> reply) {
        CallerContext caller = CallerContext.current();
        Allowed allowed = watch.check(caller.userId(), caller.role(), request.getId());
        Resume resume = Callers.CUSTOMER.equals(allowed.role())
                ? history.resume(allowed.userId(), allowed.video().id()) : new Resume(null, 0);
        reply.onNext(watchVideo(allowed, settings.media(), resume));
        reply.onCompleted();
    }

    @Override
    public void savePosition(SavePositionRequest request, StreamObserver<SavePositionResponse> reply) {
        history.save(Callers.customerId(), request.getVideoId(), request.getPositionSec(), request.getPlayedSec(),
                request.getEnded());
        reply.onNext(SavePositionResponse.newBuilder().setSaved(true).build());
        reply.onCompleted();
    }

    @Override
    public void listHistory(HistoryRequest request, StreamObserver<HistoryPage> reply) {
        UUID customer = Callers.customerId();
        HistoryService.Page page = history.list(customer, request.getSearch(), request.getContinueWatching(),
                request.getPage().getFirst(), request.getPage().getAfter());
        HistoryPage.Builder answer = HistoryPage.newBuilder().setPageInfo(PageInfo.newBuilder()
                .setEndCursor(page.endCursor()).setHasNextPage(page.hasNextPage()));
        page.entries().forEach(entry -> answer.addItems(entry(entry, settings.media())));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    @Override
    public void removeHistoryEntry(IdRequest request, StreamObserver<RemovedCount> reply) {
        int removed = history.remove(Callers.customerId(), request.getId());
        reply.onNext(RemovedCount.newBuilder().setRemoved(removed).build());
        reply.onCompleted();
    }

    @Override
    public void clearHistory(Empty request, StreamObserver<RemovedCount> reply) {
        int removed = history.clear(Callers.customerId());
        reply.onNext(RemovedCount.newBuilder().setRemoved(removed).build());
        reply.onCompleted();
    }

    static HistoryEntry entry(Entry entry, ListSettings.Media media) {
        VideoCard.Builder card = VideoCard.newBuilder()
                .setId(entry.videoId().toString())
                .setTitle(entry.title())
                .setThumbnailUrl(media.url(entry.thumbnailKey()))
                .setChannelId(entry.vendorId().toString())
                .setChannelName(entry.channelName())
                .setDurationSec(entry.durationSec())
                .setViewCount(entry.viewCount());
        if (entry.publishedAt() != null) {
            card.setPublishedAt(timestamp(entry.publishedAt()));
        }
        HistoryEntry.Builder answer = HistoryEntry.newBuilder().setVideo(card)
                .setLastWatchedAt(timestamp(entry.lastWatchedAt())).setFinished(entry.finished());
        if (entry.resumePositionSec() != null) {
            answer.setResumePositionSec(entry.resumePositionSec());
        }
        return answer.build();
    }

    static WatchVideo watchVideo(Allowed allowed, ListSettings.Media media, Resume resume) {
        WatchStore.Video video = allowed.video();
        WatchVideo.Builder answer = WatchVideo.newBuilder()
                .setId(video.id().toString())
                .setTitle(video.title())
                .setDescription(video.description())
                .setChannel(Channel.newBuilder().setId(video.vendorId().toString()).setName(video.channelName())
                        .setSubscriberCount(video.subscribers()))
                .setPublishedAt(timestamp(video.publishedAt()))
                .setDurationSec(video.durationSec())
                .setViewCount(video.viewCount())
                .addAllQualities(video.qualities())
                .setLikeCount(video.likeCount())
                .setPlayedSec(resume.playedSec())
                .setThumbnailUrl(media.url(video.thumbnailKey()));
        if (allowed.own()) {
            answer.setUploadedAt(timestamp(video.uploadedAt()));
        }
        if (resume.positionSec() != null) {
            answer.setResumePositionSec(resume.positionSec());
        }
        return answer.build();
    }

    @Override
    public void listMyVideos(MyVideosRequest request, StreamObserver<MyVideoPage> reply) {
        UUID vendor = Callers.vendorId();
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

    /**
     * GetVendorDashboard (VID-09, FR-VD-01, FR-VD-03, FR-VD-05): VENDOR, their own numbers, current when asked (no
     * cache; the copied counts up to about 5 s old). The top videos are full MyVideo items, as the list shows them.
     */
    @Override
    public void getVendorDashboard(Empty request, StreamObserver<VendorDashboard> reply) {
        UUID vendor = Callers.vendorId();
        MyVideosStore.Dashboard dashboard = myVideos.dashboard(vendor, settings.dashboard().topVideos());
        VendorDashboard.Builder answer = VendorDashboard.newBuilder().setSubscriberCount(dashboard.subscribers())
                .setAvailableCount(dashboard.available()).setPreparingCount(dashboard.preparing())
                .setDeleteFailedCount(dashboard.deleteFailed()).setTotalViews(dashboard.views())
                .setTotalLikes(dashboard.likes());
        dashboard.top().forEach(row -> answer.addTopVideos(item(row, settings.media())));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    @Override
    public void myVideoSuggestions(TextRequest request, StreamObserver<SuggestionsResponse> reply) {
        UUID vendor = Callers.vendorId();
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
