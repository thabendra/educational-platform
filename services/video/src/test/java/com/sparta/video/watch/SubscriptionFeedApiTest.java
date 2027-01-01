package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;

import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.common.v1.VideoCard;
import com.sparta.contracts.engagement.v1.SubscribedChannelsResponse;
import com.sparta.contracts.engagement.v1.SubscriptionLookupServiceGrpc;
import com.sparta.contracts.engagement.v1.UserRequest;
import com.sparta.contracts.video.v1.HomeFeed;
import com.sparta.contracts.video.v1.HomeFeedRequest;
import com.sparta.contracts.video.v1.VideoCardPage;
import com.sparta.contracts.video.v1.VideoServiceGrpc;
import com.sparta.contracts.video.v1.VideoServiceGrpc.VideoServiceBlockingStub;
import com.sparta.video.TestAccount;
import com.sparta.video.home.FeedCache;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/**
 * Home's From your subscriptions and See all through gRPC on the whole Video (VID-14, AC-1 to AC-5), Engagement played
 * by {@link TestAccount#ENGAGEMENT}. Every test starts with no other AVAILABLE video and no cached Latest page.
 */
class SubscriptionFeedApiTest extends WatchApiSupport {

    static final java.time.Duration NO_DELAY = java.time.Duration.ZERO;

    @Autowired
    FeedCache feedCache;

    ManagedChannel channel;
    UUID customer;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("UPDATE videos SET status = 'DELETED', version = version + 1 WHERE status = 'AVAILABLE'");
        feedCache.evict();
        customer = UUID.randomUUID();
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
        following();   // no channel again, and no failure, for the next test
        TestAccount.ENGAGEMENT.delay(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod(), NO_DELAY);
    }

    VideoServiceBlockingStub asCustomer() {
        return as(customer, "CUSTOMER", channel);
    }

    /** Engagement answers these channel ids (as strings: a test may send one that is no id). */
    static void following(String... channels) {
        TestAccount.ENGAGEMENT.answer(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod(),
                request -> SubscribedChannelsResponse.newBuilder().addAllChannelIds(List.of(channels)).build());
    }

    static void engagementFails() {
        TestAccount.ENGAGEMENT.fail(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod(),
                Status.Code.UNAVAILABLE);
    }

    /** {@code count} AVAILABLE videos of {@code vendor}, the newest {@code newestSecondsAgo} ago, a minute apart. */
    List<UUID> videos(UUID vendor, int count, long newestSecondsAgo) {
        List<UUID> videos = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            UUID video = video(vendor, "AVAILABLE");
            sql.update("UPDATE videos SET published_at = now() - make_interval(secs => ?), version = version + 1"
                    + " WHERE id = ?", newestSecondsAgo + 60L * i, video);
            videos.add(video);
        }
        return videos;
    }

    static List<String> ids(List<VideoCard> cards) {
        return cards.stream().map(VideoCard::getId).toList();
    }

    double count(String result) {
        var counter = meters.find("video.home.subscriptions").tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }

    @Test
    void ac1_threeChannels20Videos_the12NewestFirst_plusLatest() {
        UUID a = vendor();
        UUID b = vendor();
        UUID c = vendor();
        List<UUID> all = new ArrayList<>();
        all.addAll(videos(a, 7, 10));
        all.addAll(videos(b, 7, 20));
        all.addAll(videos(c, 6, 30));
        UUID notFollowed = videos(vendor(), 1, 0).getFirst();   // the newest of all, in Latest only
        following(a.toString(), b.toString(), c.toString());
        double shown = count("shown");

        HomeFeed home = asCustomer().getHomeFeed(HomeFeedRequest.getDefaultInstance());
        List<String> expected = sql.queryForList("SELECT id::text FROM videos WHERE id = ANY (?::uuid[])"
                + " ORDER BY published_at DESC, id DESC LIMIT 12", String.class, array(all));
        assertThat(ids(home.getSubscriptionsList())).containsExactlyElementsOf(expected)
                .doesNotContain(notFollowed.toString());
        assertThat(home.getHasMoreSubscriptions()).isTrue();
        assertThat(home.getLatest().getItems(0).getId()).isEqualTo(notFollowed.toString());
        assertThat(home.getLatest().getItemsCount()).isEqualTo(12);
        assertThat(count("shown") - shown).isEqualTo(1);
        assertThat(TestAccount.ENGAGEMENT.requests(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod()))
                .extracting(UserRequest::getUserId).contains(customer.toString());
    }

    @Test
    void ac2_noSubscriptions_orChannelsWithoutVideos_theSectionIsHidden() {
        videos(vendor(), 3, 0);
        double empty = count("empty");
        HomeFeed none = asCustomer().getHomeFeed(HomeFeedRequest.getDefaultInstance());
        assertThat(none.getSubscriptionsCount()).isZero();
        assertThat(none.getHasMoreSubscriptions()).isFalse();
        assertThat(none.getLatest().getItemsCount()).isEqualTo(3);

        following(vendor().toString(), "not-an-id");
        assertThat(asCustomer().getHomeFeed(HomeFeedRequest.getDefaultInstance()).getSubscriptionsCount()).isZero();
        assertThat(count("empty") - empty).isEqualTo(2);
    }

    @Test
    void ac3_engagementFailing_latestOnly_noError(CapturedOutput output) {
        UUID followed = vendor();
        videos(followed, 2, 0);
        following(followed.toString());
        engagementFails();
        double hidden = count("hidden_error");
        HomeFeed home = asCustomer().getHomeFeed(HomeFeedRequest.getDefaultInstance());
        assertThat(home.getSubscriptionsCount()).isZero();
        assertThat(home.getLatest().getItemsCount()).isEqualTo(2);
        assertThat(count("hidden_error") - hidden).isEqualTo(1);
        assertThat(output.getOut()).doesNotContain(followed.toString());
    }

    @Test
    void ac3_engagementTooSlow_theSectionIsHiddenInTime() {
        UUID followed = vendor();
        videos(followed, 2, 0);
        following(followed.toString());
        TestAccount.ENGAGEMENT.delay(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod(),
                java.time.Duration.ofMillis(1300));
        long start = System.nanoTime();
        HomeFeed home = asCustomer().getHomeFeed(HomeFeedRequest.getDefaultInstance());
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(1900);
        assertThat(home.getSubscriptionsCount()).isZero();
        assertThat(home.getLatest().getItemsCount()).isEqualTo(2);
    }

    @Test
    void ac4_seeAllWith30Videos_pagesAs12_12_6_withoutDuplicates() {
        UUID a = vendor();
        UUID b = vendor();
        List<UUID> all = new ArrayList<>(videos(a, 15, 10));
        all.addAll(videos(b, 15, 40));
        videos(vendor(), 5, 0);   // not followed
        following(a.toString(), b.toString());

        List<Integer> sizes = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        String after = "";
        VideoCardPage page;
        do {
            page = asCustomer().listSubscriptionFeed(PageRequest.newBuilder().setAfter(after).build());
            sizes.add(page.getItemsCount());
            seen.addAll(ids(page.getItemsList()));
            after = page.getPageInfo().getEndCursor();
        } while (page.getPageInfo().getHasNextPage());
        assertThat(sizes).containsExactly(12, 12, 6);
        assertThat(seen).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(
                all.stream().map(UUID::toString).toList());

        String latestCursor = asCustomer().listLatest(PageRequest.getDefaultInstance()).getPageInfo().getEndCursor();
        assertThat(refused(() -> asCustomer().listSubscriptionFeed(PageRequest.newBuilder().setAfter(latestCursor)
                .build()))).as("Latest's cursor").isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> asCustomer().listSubscriptionFeed(PageRequest.newBuilder().setFirst(25).build())))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void ac5_engagementFailing_seeAllIsServiceUnavailable() {
        engagementFails();
        assertThat(refused(() -> asCustomer().listSubscriptionFeed(PageRequest.getDefaultInstance())))
                .isEqualTo(Status.Code.UNAVAILABLE);
    }

    @Test
    void onlyACustomer() {
        for (String role : List.of("VENDOR", "SUPER_ADMIN")) {
            assertThat(refused(() -> as(customer, role, channel).getHomeFeed(HomeFeedRequest.getDefaultInstance())))
                    .as(role).isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> as(customer, role, channel).listSubscriptionFeed(PageRequest.getDefaultInstance())))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> VideoServiceGrpc.newBlockingStub(channel)
                .getHomeFeed(HomeFeedRequest.getDefaultInstance()))).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(refused(() -> asCustomer().getHomeFeed(HomeFeedRequest.newBuilder().setFirst(25).build())))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    static String array(List<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",", "{", "}"));
    }
}
