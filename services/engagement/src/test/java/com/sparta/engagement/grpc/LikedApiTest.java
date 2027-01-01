package com.sparta.engagement.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc.EngagementServiceBlockingStub;
import com.sparta.contracts.engagement.v1.LikedEntry;
import com.sparta.contracts.engagement.v1.LikedPage;
import com.sparta.contracts.engagement.v1.SearchPageRequest;
import com.sparta.engagement.TestAws;
import com.sparta.engagement.TestSync;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.id.Ids;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;

/**
 * ListLiked (ENG-10 AC-1 to AC-5) through gRPC on a whole Engagement with real PostgreSQL: my current likes of
 * AVAILABLE videos, newest like first, 12 a page, searched by title or channel, with the lists' paging rules.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + LikedApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class LikedApiTest {

    static final String SERVER = "engagement-liked-test";

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
    }

    @Autowired
    JdbcTemplate sql;

    ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sql.update("DELETE FROM likes");
        sql.update("DELETE FROM video_counters");
        sql.update("DELETE FROM count_dirty");
        sql.update("DELETE FROM video_copy");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    @Test
    void ac1_fifteenLikesComeAsTwelveThenThreeNewestFirst() {
        UUID me = Ids.newId();
        List<UUID> newestFirst = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            newestFirst.add(liked(me, video("Video " + i, "Shop"), i + " hours"));   // i hours ago: 0 newest
        }

        LikedPage first = list(me, "", 0, "");
        LikedPage second = list(me, "", 0, first.getPageInfo().getEndCursor());

        assertThat(first.getItemsCount()).isEqualTo(12);
        assertThat(first.getPageInfo().getHasNextPage()).isTrue();
        assertThat(second.getItemsCount()).isEqualTo(3);
        assertThat(second.getPageInfo().getHasNextPage()).isFalse();
        assertThat(second.getPageInfo().getEndCursor()).isEmpty();
        List<String> all = new ArrayList<>(ids(first));
        all.addAll(ids(second));
        assertThat(all).containsExactlyElementsOf(newestFirst.stream().map(UUID::toString).toList());
        assertThat(first.getItems(0).getLikedAt().getSeconds()).isGreaterThan(first.getItems(1).getLikedAt().getSeconds());
    }

    @Test
    void sameTimeLikesAreOrderedByVideoIdWithoutGapsOrDuplicates() {
        UUID me = Ids.newId();
        for (int i = 0; i < 7; i++) {
            liked(me, video("Same " + i, "Shop"), "1 hour");
        }
        List<String> seen = new ArrayList<>();
        String after = "";
        do {
            LikedPage page = list(me, "", 3, after);
            seen.addAll(ids(page));
            after = page.getPageInfo().getEndCursor();
        } while (!after.isEmpty());

        assertThat(seen).hasSize(7).doesNotHaveDuplicates();
    }

    @Test
    void ac2_aNewLikeIsAtTheTopAndAnUndoKeepsItsPlace() {
        UUID me = Ids.newId();
        UUID old = liked(me, video("Old", "Shop"), "2 days");
        UUID middle = liked(me, video("Middle", "Shop"), "1 day");
        UUID fresh = video("Fresh", "Shop");

        like(me, fresh);
        assertThat(ids(list(me, "", 0, ""))).containsExactly(fresh.toString(), middle.toString(), old.toString());

        unlike(me, old);
        sql.update("UPDATE likes SET unliked_at = now() - interval '5 seconds' WHERE video_id = ?", old);
        like(me, old);   // an Undo: back in its place
        assertThat(ids(list(me, "", 0, ""))).containsExactly(fresh.toString(), middle.toString(), old.toString());

        unlike(me, old);
        sql.update("UPDATE likes SET unliked_at = now() - interval '11 seconds' WHERE video_id = ?", old);
        like(me, old);   // a fresh like: on top
        assertThat(ids(list(me, "", 0, ""))).containsExactly(old.toString(), fresh.toString(), middle.toString());
    }

    @Test
    void ac3_theSearchMatchesTheTitleOrTheChannel() {
        UUID me = Ids.newId();
        UUID byTitle = liked(me, video("Java basics", "Cooking Corner"), "1 hour");
        UUID byChannel = liked(me, video("Pasta at home", "Java Hub"), "2 hours");
        liked(me, video("Kotlin tips", "Code Shop"), "3 hours");
        UUID percent = liked(me, video("100% pasta", "Shop"), "4 hours");
        liked(me, video("1000 pastas", "Shop"), "5 hours");
        UUID underscore = liked(me, video("snake_case", "Shop"), "6 hours");
        liked(me, video("snakeXcase", "Shop"), "7 hours");

        assertThat(ids(list(me, "  JAVA ", 0, ""))).containsExactly(byTitle.toString(), byChannel.toString());
        assertThat(ids(list(me, "0%", 0, ""))).containsExactly(percent.toString());
        assertThat(ids(list(me, "e_c", 0, ""))).containsExactly(underscore.toString());
        assertThat(ids(list(me, "nothing like it", 0, ""))).isEmpty();
    }

    @Test
    void aRenamedChannelIsFoundByItsNewName() {
        UUID me = Ids.newId();
        UUID video = liked(me, video("Bread", "Old Bakery"), "1 hour");
        sql.update("UPDATE video_copy SET channel_name = 'New Bakery' WHERE video_id = ?", video);

        assertThat(ids(list(me, "new bakery", 0, ""))).containsExactly(video.toString());
        assertThat(ids(list(me, "old bakery", 0, ""))).isEmpty();
    }

    @Test
    void ac4_deletedVideosGoOldLikesStay() {
        UUID me = Ids.newId();
        UUID yearOld = liked(me, video("From last year", "Shop"), "1 year");
        UUID deleted = liked(me, video("Gone", "Shop"), "1 hour");
        sql.update("UPDATE video_copy SET status = 'DELETED' WHERE video_id = ?", deleted);
        UUID suspendedVendors = liked(me, video("Still here", "Suspended Shop"), "2 hours");   // stays AVAILABLE (E-4)
        UUID unliked = liked(me, video("Unliked", "Shop"), "3 hours");
        sql.update("UPDATE likes SET unliked_at = now() WHERE video_id = ?", unliked);

        assertThat(ids(list(me, "", 0, ""))).containsExactly(suspendedVendors.toString(), yearOld.toString());
    }

    @Test
    void ac5_noLikesIsAnEmptyList() {
        LikedPage page = list(Ids.newId(), "", 0, "");

        assertThat(page.getItemsList()).isEmpty();
        assertThat(page.getPageInfo().getHasNextPage()).isFalse();
        assertThat(page.getPageInfo().getEndCursor()).isEmpty();
    }

    @Test
    void onlyMyOwnLikes() {
        UUID me = Ids.newId();
        UUID someoneElse = Ids.newId();
        UUID mine = liked(me, video("Mine", "Shop"), "1 hour");
        liked(someoneElse, video("Theirs", "Shop"), "1 hour");

        assertThat(ids(list(me, "", 0, ""))).containsExactly(mine.toString());
    }

    @Test
    void thePageRules() {
        UUID me = Ids.newId();
        for (int i = 0; i < 52; i++) {
            liked(me, video("V" + i, "Shop"), i + " minutes");
        }

        assertThat(list(me, "", 0, "").getItemsCount()).isEqualTo(12);
        assertThat(list(me, "", 50, "").getItemsCount()).isEqualTo(50);
        assertThat(refused(() -> list(me, "", 51, ""))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> list(me, "x".repeat(51), 0, ""))).isEqualTo(Status.Code.INVALID_ARGUMENT);

        String cursor = list(me, "", 2, "").getPageInfo().getEndCursor();
        String edited = cursor.substring(0, cursor.length() - 2) + (cursor.endsWith("AA") ? "BB" : "AA");
        assertThat(refused(() -> list(me, "", 2, edited))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> list(me, "shop", 2, cursor))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(refused(() -> list(me, "", 2, "not-a-cursor"))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(list(me, "", 2, cursor).getItemsCount()).isEqualTo(2);   // the real one still works
    }

    @Test
    void anotherListsCursorIsRefused() {
        UUID me = Ids.newId();
        for (int i = 0; i < 3; i++) {
            UUID vendor = Ids.newId();
            sql.update("INSERT INTO user_copy (user_id, role, username, vendor_name, version, status, status_version)"
                    + " VALUES (?, 'VENDOR', ?, ?, 1, 'ACTIVE', 1)", vendor, "v" + i + vendor.toString().substring(0, 6),
                    "Shop " + i);
            stub(me, "CUSTOMER").subscribe(IdRequest.newBuilder().setId(vendor.toString()).build());
        }
        liked(me, video("V", "Shop"), "1 hour");
        String subscriptionsCursor = stub(me, "CUSTOMER").listMySubscriptions(SearchPageRequest.newBuilder()
                .setPage(PageRequest.newBuilder().setFirst(1)).build()).getPageInfo().getEndCursor();

        assertThat(subscriptionsCursor).isNotEmpty();
        assertThat(refused(() -> list(me, "", 2, subscriptionsCursor))).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void onlyACustomerHasALikedList() {
        for (String role : new String[] {"VENDOR", "SUPER_ADMIN"}) {
            assertThat(refused(() -> stub(Ids.newId(), role).listLiked(SearchPageRequest.getDefaultInstance())))
                    .isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        assertThat(refused(() -> stub(null, null).listLiked(SearchPageRequest.getDefaultInstance())))
                .isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID video(String title, String channel) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO video_copy (video_id, vendor_id, status, title, channel_name, version)"
                + " VALUES (?, ?, 'AVAILABLE', ?, ?, 1)", id, Ids.newId(), title, channel);
        return id;
    }

    /** A current like of {@code video}, made {@code ago} ago. */
    UUID liked(UUID me, UUID video, String ago) {
        sql.update("INSERT INTO likes (user_id, video_id, liked_at) VALUES (?, ?, now() - ?::interval)", me, video, ago);
        return video;
    }

    void like(UUID me, UUID video) {
        stub(me, "CUSTOMER").like(IdRequest.newBuilder().setId(video.toString()).build());
    }

    void unlike(UUID me, UUID video) {
        stub(me, "CUSTOMER").unlike(IdRequest.newBuilder().setId(video.toString()).build());
    }

    LikedPage list(UUID me, String search, int first, String after) {
        return stub(me, "CUSTOMER").listLiked(SearchPageRequest.newBuilder().setSearch(search)
                .setPage(PageRequest.newBuilder().setFirst(first).setAfter(after)).build());
    }

    static List<String> ids(LikedPage page) {
        return page.getItemsList().stream().map(LikedEntry::getVideoId).toList();
    }

    EngagementServiceBlockingStub stub(UUID user, String role) {
        EngagementServiceBlockingStub stub = EngagementServiceGrpc.newBlockingStub(channel);
        if (user == null) {
            return stub;
        }
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, user.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }
}
