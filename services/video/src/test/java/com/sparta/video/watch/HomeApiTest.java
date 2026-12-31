package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.contracts.common.v1.IdsRequest;
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.common.v1.VideoCard;
import com.sparta.contracts.video.v1.VideoCardPage;
import com.sparta.contracts.video.v1.VideoServiceGrpc;
import com.sparta.contracts.video.v1.VideoServiceGrpc.VideoServiceBlockingStub;
import com.sparta.platform.conventions.CursorCodec;
import com.sparta.video.home.FeedCache;
import com.sparta.video.home.FeedRedis;
import com.sparta.video.home.FeedSettings;
import com.sparta.video.home.FeedStore;
import com.sparta.video.home.HomeService;
import com.sparta.video.home.LatestPage;
import com.sparta.video.vendor.VendorSignals;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/**
 * Latest videos and cards by ids through gRPC on the whole Video (VID-13, AC-1 to AC-6), with the real Lua scripts on
 * Video Redis. Every test starts with no other AVAILABLE video and no cached page.
 */
class HomeApiTest extends WatchApiSupport {

    @Autowired
    FeedCache feedCache;
    @Autowired
    FeedRedis feedRedis;
    @Autowired
    FeedStore feedStore;
    @Autowired
    FeedSettings feedSettings;
    @Autowired
    CursorCodec cursors;
    @Autowired
    ApplicationEventPublisher events;
    @Autowired
    com.sparta.video.home.SubscriptionFeed subscriptionFeed;
    @Autowired
    com.sparta.video.home.ChannelStore channelStore;
    @Autowired
    com.sparta.video.myvideos.ListSettings listSettings;
    @Autowired
    TransactionTemplate transactions;

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("UPDATE videos SET status = 'DELETED', version = version + 1 WHERE status = 'AVAILABLE'");
        feedRedis.warm();
        feedCache.evict();
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    VideoServiceBlockingStub customer() {
        return as(UUID.randomUUID(), "CUSTOMER", channel);
    }

    static PageRequest page(int first, String after) {
        return PageRequest.newBuilder().setFirst(first).setAfter(after).build();
    }

    /** {@code count} AVAILABLE videos, published a second apart, the first one the newest; newest first. */
    List<UUID> published(int count) {
        UUID vendor = vendor();
        List<UUID> videos = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            UUID video = video(vendor, "AVAILABLE");
            sql.update("UPDATE videos SET published_at = now() - make_interval(secs => ?), version = version + 1"
                    + " WHERE id = ?", i + 1, video);
            videos.add(video);
        }
        return videos;
    }

    static List<String> ids(VideoCardPage page) {
        return page.getItemsList().stream().map(VideoCard::getId).toList();
    }

    static List<String> strings(List<UUID> ids) {
        return ids.stream().map(UUID::toString).toList();
    }

    double count(String layer, String result) {
        var counter = meters.find("video.feed.cache").tag("layer", layer).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }

    @Test
    void ac1_30Available_pageAs12_12_6_newestFirst_availableOnly() {
        List<UUID> videos = published(30);
        UUID vendor = vendor();
        video(vendor, "PREPARING");
        video(vendor, "PREPARING");

        List<Integer> sizes = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        String after = "";
        VideoCardPage page;
        do {
            page = customer().listLatest(page(0, after));
            sizes.add(page.getItemsCount());
            seen.addAll(ids(page));
            after = page.getPageInfo().getEndCursor();
        } while (page.getPageInfo().getHasNextPage());
        assertThat(sizes).containsExactly(12, 12, 6);
        assertThat(seen).containsExactlyElementsOf(strings(videos));

        VideoCard card = customer().listLatest(page(0, "")).getItems(0);
        assertThat(card.getChannelName()).isEqualTo("Kim Films");
        assertThat(card.getThumbnailUrl()).isEqualTo("https://media.sparta.example/thumbnails/" + card.getId() + "/1.jpg");
        assertThat(card.getDurationSec()).isEqualTo(3540);
        assertThat(card.getViewCount()).isEqualTo(9);
        assertThat(card.hasPublishedAt()).isTrue();
    }

    @Test
    void ac2_aVideoPublishedWhileScrolling_noDuplicateAndNoSkip() {
        List<UUID> videos = published(30);
        VideoCardPage first = customer().listLatest(page(0, ""));
        published(1);   // newer than every card shown
        feedCache.evict();
        VideoCardPage second = customer().listLatest(page(0, first.getPageInfo().getEndCursor()));
        assertThat(ids(second)).containsExactlyElementsOf(strings(videos.subList(12, 24)));
    }

    @Test
    void ac3_anEmptyCacheAnd200ParallelRequests_oneDatabaseQuery() throws Exception {
        published(15);
        double builds = count("db", "build") + count("db", "wait") + count("db", "fallback");
        ExecutorService pool = Executors.newFixedThreadPool(50);
        try {
            List<Callable<VideoCardPage>> calls = Collections.nCopies(200, () -> customer().listLatest(page(0, "")));
            for (var answer : pool.invokeAll(calls)) {
                assertThat(answer.get().getItemsCount()).isEqualTo(12);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("db", "build") + count("db", "wait") + count("db", "fallback") - builds).isEqualTo(1);
    }

    @Test
    void ac3_fourPodsSharingRedis_oneBuildsTheOthersWait() throws Exception {
        published(15);
        AtomicInteger queries = new AtomicInteger();
        List<FeedCache> pods = List.of(pod(), pod(), pod(), pod());
        ExecutorService pool = Executors.newFixedThreadPool(40);
        try {
            List<Callable<LatestPage>> calls = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                FeedCache pod = pods.get(i % pods.size());
                calls.add(() -> pod.firstPage(() -> {
                    queries.incrementAndGet();
                    sleep(100);
                    return new LatestPage(feedStore.latest(null, 12), "", true, java.time.Instant.now());
                }));
            }
            for (var answer : pool.invokeAll(calls)) {
                assertThat(answer.get().items()).hasSize(12);
            }
        } finally {
            pool.shutdownNow();
            pods.forEach(FeedCache::close);
        }
        assertThat(queries).hasValue(1);
    }

    FeedCache pod() {
        return new FeedCache(feedRedis, feedSettings, meters);
    }

    @Test
    void ac4_aDeletedVideoIsGoneFromTheFirstPageAfter6s() throws Exception {
        List<UUID> videos = published(3);
        assertThat(ids(customer().listLatest(page(0, "")))).contains(videos.getFirst().toString());
        sql.update("UPDATE videos SET status = 'DELETED', version = version + 1 WHERE id = ?", videos.getFirst());
        feedRedis.evict();   // what the delete does (VID-16); this pod's own copy lives on up to 5 s
        Thread.sleep(6000);
        assertThat(ids(customer().listLatest(page(0, "")))).doesNotContain(videos.getFirst().toString())
                .containsExactlyElementsOf(strings(videos.subList(1, 3)));
    }

    @Test
    void ac5_videoRedisStopped_homeStillWorks() {
        List<UUID> videos = published(14);
        LettuceConnectionFactory stopped = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 1));
        stopped.afterPropertiesSet();
        FeedRedis down = new FeedRedis(new StringRedisTemplate(stopped), feedSettings);
        FeedCache cache = new FeedCache(down, feedSettings, meters);
        HomeService home = new HomeService(feedStore, cache, cursors, feedSettings, subscriptionFeed,
                channelStore, listSettings, meters);
        try {
            double fallbacks = count("db", "fallback");
            LatestPage first = home.latest(0, "");
            assertThat(first.items()).extracting(FeedStore.Card::id).containsExactlyElementsOf(videos.subList(0, 12));
            assertThat(home.latest(0, first.endCursor()).items()).extracting(FeedStore.Card::id)
                    .containsExactlyElementsOf(videos.subList(12, 14));
            assertThat(count("db", "fallback") - fallbacks).isEqualTo(1);
        } finally {
            home.close();
            cache.close();
            down.close();
            stopped.destroy();
        }
    }

    @Test
    void ac6_anEditedCursorIsRefused_andTheSizeRules() {
        published(14);
        String cursor = customer().listLatest(page(0, "")).getPageInfo().getEndCursor();
        assertThat(refused(() -> customer().listLatest(page(0, cursor + "x")))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer().listLatest(page(0, "nope")))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer().listLatest(page(25, "")))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer().listLatest(page(-1, "")))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(customer().listLatest(page(5, "")).getItemsCount()).isEqualTo(5);
        assertThat(customer().listLatest(page(24, "")).getItemsCount()).isEqualTo(14);
        assertThat(customer().listLatest(page(24, "")).getPageInfo().getHasNextPage()).isFalse();
    }

    @Test
    void noVideosAtAll_anEmptyPage() {
        VideoCardPage page = customer().listLatest(page(0, ""));
        assertThat(page.getItemsCount()).isZero();
        assertThat(page.getPageInfo().getHasNextPage()).isFalse();
        assertThat(page.getPageInfo().getEndCursor()).isEmpty();
    }

    @Test
    void cardsByIds_inTheOrderAsked_andAtMost100() {
        List<UUID> videos = published(3);
        UUID preparing = video(vendor(), "PREPARING");
        IdsRequest asked = IdsRequest.newBuilder().addIds(videos.get(2).toString()).addIds("nope")
                .addIds(preparing.toString()).addIds(UUID.randomUUID().toString()).addIds(videos.get(0).toString())
                .build();
        assertThat(customer().getVideoCards(asked).getItemsList()).extracting(VideoCard::getId)
                .containsExactly(videos.get(2).toString(), videos.get(0).toString());
        IdsRequest many = IdsRequest.newBuilder().addAllIds(Collections.nCopies(101, videos.get(0).toString())).build();
        assertThat(refused(() -> customer().getVideoCards(many))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void aRenamedVendor_dropsTheCachedFirstPage() {
        published(2);
        customer().listLatest(page(0, ""));
        assertThat(redis.hasKey(FeedRedis.VALUE)).isTrue();
        transactions.executeWithoutResult(status -> events.publishEvent(new VendorSignals.Renamed(UUID.randomUUID())));
        assertThat(redis.hasKey(FeedRedis.VALUE)).isFalse();
    }

    @Test
    void onlyACustomer() {
        UUID user = UUID.randomUUID();
        for (String role : List.of("VENDOR", "SUPER_ADMIN")) {
            assertThat(refused(() -> as(user, role, channel).listLatest(page(0, "")))).as(role)
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> as(user, role, channel).getVideoCards(IdsRequest.getDefaultInstance())))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> VideoServiceGrpc.newBlockingStub(channel).listLatest(page(0, ""))))
                .isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
