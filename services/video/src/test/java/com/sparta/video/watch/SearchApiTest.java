package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.IdsRequest;
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.common.v1.VideoCard;
import com.sparta.contracts.video.v1.Channel;
import com.sparta.contracts.video.v1.ChannelVideosRequest;
import com.sparta.contracts.video.v1.SearchRequest;
import com.sparta.contracts.video.v1.SearchResponse;
import com.sparta.contracts.video.v1.TextRequest;
import com.sparta.contracts.video.v1.VideoCardPage;
import com.sparta.contracts.video.v1.VideoServiceGrpc;
import com.sparta.contracts.video.v1.VideoServiceGrpc.VideoServiceBlockingStub;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/**
 * Search and channels through gRPC on the whole Video (VID-15, AC-1 to AC-5). Every test starts with no other
 * AVAILABLE video; the other tests' channels are named so that "java" matches none of them.
 */
class SearchApiTest extends WatchApiSupport {

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("UPDATE videos SET status = 'DELETED', version = version + 1 WHERE status = 'AVAILABLE'");
        sql.update("UPDATE vendor_copy SET status = 'DELETED', status_version = status_version + 1"
                + " WHERE lower(channel_name) LIKE '%java%' AND status <> 'DELETED'");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    VideoServiceBlockingStub customer() {
        return as(UUID.randomUUID(), "CUSTOMER", channel);
    }

    /** A channel of {@code name} with {@code status} and 42 subscribers. */
    UUID channel(String name, String status) {
        UUID id = vendor();
        sql.update("UPDATE vendor_copy SET channel_name = ?, status = ?, name_version = name_version + 1,"
                + " status_version = status_version + 1 WHERE vendor_id = ?", name, status, id);
        return id;
    }

    /** An AVAILABLE video of {@code vendor} titled {@code title}, published {@code secondsAgo}. */
    UUID titled(UUID vendor, String title, long secondsAgo) {
        UUID video = video(vendor, "AVAILABLE");
        sql.update("UPDATE videos SET title = ?, published_at = now() - make_interval(secs => ?),"
                + " version = version + 1 WHERE id = ?", title, secondsAgo, video);
        return video;
    }

    /** {@code count} AVAILABLE videos of {@code vendor} in one statement; every tenth one has Java in its title. */
    void seeded(UUID vendor, int count) {
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height, duration_s, view_count, like_count, ladder, thumbnail_key, published_at)"
                + " SELECT gen_random_uuid(), ?, 'AVAILABLE', CASE WHEN i % 10 = 0 THEN 'Java lesson ' || i"
                + " ELSE 'Cooking ' || i END, 'About it', 'seed-t' || i || ?, 'seed-d' || i || ?, 1, 1280, 720, 600,"
                + " 0, 0, '{720p}'::varchar(8)[], 'thumbnails/seed/1.jpg', now() - make_interval(secs => 100 + i)"
                + " FROM generate_series(1, ?) i", vendor, vendor.toString(), vendor.toString(), count);
        sql.execute("ANALYZE videos");
    }

    static SearchRequest search(String text, String after) {
        return SearchRequest.newBuilder().setText(text).setPage(PageRequest.newBuilder().setAfter(after)).build();
    }

    static ChannelVideosRequest channelPage(UUID id, String after) {
        return ChannelVideosRequest.newBuilder().setChannelId(id.toString())
                .setPage(PageRequest.newBuilder().setAfter(after)).build();
    }

    static List<String> ids(VideoCardPage page) {
        return page.getItemsList().stream().map(VideoCard::getId).toList();
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }

    @Test
    void ac1_2000Videos_upTo3ChannelsThenVideos_inTime_andSuggestions() {
        UUID cooking = channel("Daily Cooking", "ACTIVE");
        seeded(cooking, 2000);
        for (String name : List.of("Java Masters", "Learn Java", "JavaScript Pros", "Java Coffee Club")) {
            titled(channel(name, "ACTIVE"), "Spring tips", 1);
        }
        customer().search(search("java", ""));   // the first call warms the pool and the plan
        customer().searchSuggestions(TextRequest.newBuilder().setText("jav").build());

        long start = System.nanoTime();
        SearchResponse first = customer().search(search("java", ""));
        long searchMs = (System.nanoTime() - start) / 1_000_000;
        start = System.nanoTime();
        List<String> titles = customer().searchSuggestions(TextRequest.newBuilder().setText("java").build())
                .getTitlesList();
        long suggestionsMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(searchMs).isLessThan(1500);
        assertThat(suggestionsMs).isLessThan(500);
        assertThat(first.getChannelsList()).hasSize(3).extracting(Channel::getName).allMatch(n -> n.contains("Java"));
        assertThat(first.getVideos().getItemsCount()).isEqualTo(12);
        assertThat(first.getVideos().getItemsList()).extracting(VideoCard::getTitle).first().isEqualTo("Spring tips");
        assertThat(titles).hasSize(10).allMatch(t -> t.toLowerCase().contains("java"));

        SearchResponse second = customer().search(search("JAVA ", first.getVideos().getPageInfo().getEndCursor()));
        assertThat(second.getChannelsCount()).as("channels on page 1 only").isZero();
        assertThat(ids(second.getVideos())).hasSize(12).doesNotContainAnyElementsOf(ids(first.getVideos()));
        assertThat(meters.counter("video.search", "kind", "search").count()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void ac2_aRemovedVendorNamedJavaHub_isNotFound() {
        UUID hub = channel("Java Hub", "DELETED");
        titled(hub, "Spring tips", 1);
        titled(hub, "Java of Java Hub", 2);
        UUID shown = titled(channel("Paused Java", "SUSPENDED"), "Streams", 3);
        SearchResponse results = customer().search(search("java", ""));
        assertThat(results.getChannelsList()).extracting(Channel::getName).containsExactly("Paused Java");
        assertThat(ids(results.getVideos())).containsExactly(shown.toString());
        assertThat(customer().searchSuggestions(TextRequest.newBuilder().setText("java").build()).getTitlesList())
                .isEmpty();
    }

    @Test
    void ac3_aChannelWith30Videos_nameSubscribers_then12_12_6() {
        UUID kim = channel("Kim Teaches", "ACTIVE");
        List<String> videos = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            videos.add(titled(kim, "Lesson " + i, i + 1).toString());
        }
        video(kim, "PREPARING");
        Channel header = customer().getChannel(IdRequest.newBuilder().setId(kim.toString()).build());
        assertThat(header.getName()).isEqualTo("Kim Teaches");
        assertThat(header.getSubscriberCount()).isEqualTo(42);

        List<Integer> sizes = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        String after = "";
        VideoCardPage page;
        do {
            page = customer().listChannelVideos(channelPage(kim, after));
            sizes.add(page.getItemsCount());
            seen.addAll(ids(page));
            after = page.getPageInfo().getEndCursor();
        } while (page.getPageInfo().getHasNextPage());
        assertThat(sizes).containsExactly(12, 12, 6);
        assertThat(seen).containsExactlyElementsOf(videos);

        String cursor = customer().listChannelVideos(channelPage(kim, "")).getPageInfo().getEndCursor();
        UUID other = channel("Other Teaches", "ACTIVE");
        assertThat(refused(() -> customer().listChannelVideos(channelPage(other, cursor))))
                .as("another channel's cursor").isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(customer().listChannelVideos(channelPage(other, "")).getItemsCount()).as("no videos").isZero();
    }

    @Test
    void ac3_anUnknownRemovedOrInvitedChannel_isNotFound() {
        UUID removed = channel("Gone Teaches", "DELETED");
        UUID invited = channel("New Teaches", "INVITED");
        for (String id : List.of(removed.toString(), invited.toString(), UUID.randomUUID().toString(), "nope")) {
            assertThat(refused(() -> customer().getChannel(IdRequest.newBuilder().setId(id).build()))).as(id)
                    .isEqualTo(Status.Code.NOT_FOUND);
            assertThat(refused(() -> customer().listChannelVideos(ChannelVideosRequest.newBuilder().setChannelId(id)
                    .build()))).isEqualTo(Status.Code.NOT_FOUND);
        }
    }

    @Test
    void ac4_emptyOrTooLongText_isRefused_andSuggestionsForNothingAreNone() {
        assertThat(refused(() -> customer().search(search("  ", "")))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer().search(search("x".repeat(101), ""))))
                .isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(customer().searchSuggestions(TextRequest.newBuilder().setText(" ").build()).getTitlesCount())
                .isZero();
        assertThat(refused(() -> customer().searchSuggestions(TextRequest.newBuilder().setText("x".repeat(101))
                .build()))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> customer().search(SearchRequest.newBuilder().setText("java")
                .setPage(PageRequest.newBuilder().setFirst(25)).build()))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void ac5_threeChannelIds_oneRemoved_twoCardsWithTheirCounts() {
        UUID a = channel("Alpha Teaches", "ACTIVE");
        UUID b = channel("Beta Teaches", "SUSPENDED");
        UUID removed = channel("Gone Teaches", "DELETED");
        titled(a, "One", 1);
        titled(a, "Two", 2);
        video(a, "PREPARING");
        titled(removed, "Three", 3);
        List<Channel> cards = customer().getChannels(IdsRequest.newBuilder().addIds(b.toString())
                .addIds(removed.toString()).addIds("nope").addIds(a.toString()).build()).getItemsList();
        assertThat(cards).extracting(Channel::getId).containsExactly(b.toString(), a.toString());
        assertThat(cards).extracting(Channel::getAvailableVideoCount).containsExactly(0, 2);
        assertThat(cards).extracting(Channel::getSubscriberCount).containsExactly(42L, 42L);
        IdsRequest many = IdsRequest.newBuilder().addAllIds(java.util.Collections.nCopies(101, a.toString())).build();
        assertThat(refused(() -> customer().getChannels(many))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void anotherSearchsCursor_isRefused() {
        UUID kim = channel("Java Teaches", "ACTIVE");
        for (int i = 0; i < 14; i++) {
            titled(kim, "Java " + i, i + 1);
        }
        String cursor = customer().search(search("java", "")).getVideos().getPageInfo().getEndCursor();
        assertThat(refused(() -> customer().search(search("teaches", cursor)))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(customer().search(search("Java", cursor)).getVideos().getItemsCount()).as("capitals don't matter")
                .isEqualTo(2);
    }

    @Test
    void onlyACustomer() {
        UUID user = UUID.randomUUID();
        for (String role : List.of("VENDOR", "SUPER_ADMIN")) {
            assertThat(refused(() -> as(user, role, channel).search(search("java", "")))).as(role)
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> as(user, role, channel).searchSuggestions(TextRequest.getDefaultInstance())))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
            assertThat(refused(() -> as(user, role, channel).getChannels(IdsRequest.getDefaultInstance())))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> VideoServiceGrpc.newBlockingStub(channel).getChannel(IdRequest.getDefaultInstance())))
                .isEqualTo(Status.Code.UNAUTHENTICATED);
    }
}
