package com.sparta.video.home;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.video.VideoApplication;
import com.sparta.video.home.FeedStore.After;
import com.sparta.video.home.FeedStore.Card;

/** The home cards' SQL on PostgreSQL (VID-13): newest first, after a card, AVAILABLE only, by ids in order. */
@Testcontainers
class FeedStoreTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    static JdbcTemplate sql;
    static FeedStore store;
    static final Instant T0 = Instant.parse("2026-12-01T10:00:00.123456Z");

    @BeforeAll
    static void migrate() {
        SpringApplication.run(VideoApplication.class, "--sparta.migrate-only=true",
                "--spring.cloud.aws.region.static=", "--spring.cloud.aws.endpoint=",
                "--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());
        sql = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
        store = new FeedStore(sql);
    }

    @BeforeEach
    void empty() {
        sql.update("DELETE FROM videos");
    }

    static UUID vendor(String channel) {
        UUID id = UUID.randomUUID();
        sql.update("INSERT INTO vendor_copy (vendor_id, channel_name, name_version, status, status_version,"
                + " rights_accepted, rights_version) VALUES (?, ?, 1, 'ACTIVE', 1, true, 1)", id, channel);
        return id;
    }

    static UUID video(UUID vendor, String status, Instant published) {
        return video(UUID.randomUUID(), vendor, status, published);
    }

    static UUID video(UUID id, UUID vendor, String status, Instant published) {
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height, duration_s, view_count, thumbnail_key, published_at)"
                + " VALUES (?, ?, ?, ?, 'd', ?, ?, 1, 1280, 720, 610, 7, ?, ?)", id, vendor, status, "Video " + id,
                "t" + id, "d" + id, "thumbnails/" + id + "/1.jpg",
                published == null ? null : published.atOffset(ZoneOffset.UTC));
        return id;
    }

    @Test
    void newestFirst_availableOnly_withTheCardsFields() {
        UUID kim = vendor("Kim Films");
        UUID old = video(kim, "AVAILABLE", T0);
        UUID newer = video(kim, "AVAILABLE", T0.plusSeconds(60));
        video(kim, "PREPARING", null);
        video(kim, "DELETED", T0.plusSeconds(120));
        video(kim, "REJECTED", null);

        List<Card> cards = store.latest(null, 12);
        assertThat(cards).extracting(Card::id).containsExactly(newer, old);
        Card card = cards.getFirst();
        assertThat(card.channelName()).isEqualTo("Kim Films");
        assertThat(card.vendorId()).isEqualTo(kim);
        assertThat(card.durationSec()).isEqualTo(610);
        assertThat(card.viewCount()).isEqualTo(7);
        assertThat(card.thumbnailKey()).isEqualTo("thumbnails/" + newer + "/1.jpg");
        assertThat(card.publishedAt()).as("microseconds kept, for the cursor").isEqualTo(T0.plusSeconds(60));
    }

    @Test
    void pagesAfterTheLastCard_withEqualTimesOrderedById() {
        UUID kim = vendor("Kim Films");
        List<UUID> expected = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            expected.add(video(kim, "AVAILABLE", T0.plus(i / 3, ChronoUnit.MINUTES)));   // three videos a minute
        }
        List<UUID> seen = new ArrayList<>();
        After after = null;
        List<Card> page;
        do {
            page = store.latest(after, 12);
            page.forEach(c -> seen.add(c.id()));
            if (!page.isEmpty()) {
                after = new After(page.getLast().publishedAt(), page.getLast().id());
            }
        } while (page.size() == 12);
        assertThat(seen).hasSize(30).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expected);
        List<Card> all = store.latest(null, 30);
        assertThat(all).extracting(Card::id).containsExactlyElementsOf(seen);

        UUID published = video(kim, "AVAILABLE", T0.plusSeconds(3600));
        Card twelfth = all.get(11);
        assertThat(store.latest(new After(twelfth.publishedAt(), twelfth.id()), 12)).extracting(Card::id)
                .as("a newer video doesn't shift a later page").doesNotContain(published)
                .containsExactlyElementsOf(seen.subList(12, 24));
    }

    @Test
    void cardsByIdsInTheOrderAsked_leavingOutMissingAndUnavailable() {
        UUID kim = vendor("Kim Films");
        UUID a = video(kim, "AVAILABLE", T0);
        UUID b = video(kim, "AVAILABLE", T0.plusSeconds(1));
        UUID preparing = video(kim, "PREPARING", null);
        assertThat(store.cards(List.of(b, UUID.randomUUID(), preparing, a))).extracting(Card::id)
                .containsExactly(b, a);
        assertThat(store.cards(List.of())).isEmpty();
    }

    static UUID titled(UUID vendor, String title, Instant published) {
        UUID id = video(vendor, "AVAILABLE", published);
        sql.update("UPDATE videos SET title = ?, version = version + 1 WHERE id = ?", title, id);
        return id;
    }

    static void status(UUID vendor, String status) {
        sql.update("UPDATE vendor_copy SET status = ?, status_version = status_version + 1 WHERE vendor_id = ?", status,
                vendor);
    }

    @Test
    void likeEscapesItsWildcards() {
        assertThat(FeedStore.like("java")).isEqualTo("%java%");
        assertThat(FeedStore.like("100%")).isEqualTo("%100\\%%");
        assertThat(FeedStore.like("a_b")).isEqualTo("%a\\_b%");
        assertThat(FeedStore.like("c:\\x")).isEqualTo("%c:\\\\x%");
    }

    @Test
    void searchFindsTitlesAndChannels_newestFirst_shownVendorsOnly() {
        UUID hub = vendor("Java Hub");
        UUID cooks = vendor("Cooks");
        UUID gone = vendor("Java Gone");
        status(gone, "DELETED");
        UUID suspended = vendor("Java Paused");
        status(suspended, "SUSPENDED");
        UUID byTitle = titled(cooks, "Coffee and JAVA", T0.plusSeconds(3));
        UUID byChannel = titled(hub, "Spring tips", T0.plusSeconds(2));
        UUID ofSuspended = titled(suspended, "Pause", T0.plusSeconds(1));
        titled(cooks, "Pasta", T0.plusSeconds(4));
        titled(gone, "Java of a removed vendor", T0.plusSeconds(5));
        UUID preparing = video(hub, "PREPARING", null);

        assertThat(store.search(FeedStore.like("java"), null, 12)).extracting(Card::id)
                .containsExactly(byTitle, byChannel, ofSuspended).doesNotContain(preparing);
        List<Card> first = store.search(FeedStore.like("java"), null, 2);
        assertThat(store.search(FeedStore.like("java"), new After(first.getLast().publishedAt(), first.getLast().id()),
                12)).extracting(Card::id).containsExactly(ofSuspended);
    }

    @Test
    void wildcardsMatchOnlyThemselves() {
        UUID kim = vendor("Kim Films");
        UUID percent = titled(kim, "100% java", T0);
        UUID underscore = titled(kim, "java_basics", T0.plusSeconds(1));
        titled(kim, "java basics", T0.plusSeconds(2));
        assertThat(store.search(FeedStore.like("%"), null, 12)).extracting(Card::id).containsExactly(percent);
        assertThat(store.search(FeedStore.like("_"), null, 12)).extracting(Card::id).containsExactly(underscore);
    }

    @Test
    void suggestionsAreDistinctTitles_closestFirst_atMostMax() {
        UUID kim = vendor("Kim Films");
        titled(kim, "Java", T0);
        titled(vendor("Other"), "Java", T0.plusSeconds(1));
        titled(kim, "Java streams in depth", T0.plusSeconds(2));
        titled(kim, "Learn Java", T0.plusSeconds(3));
        titled(kim, "Python", T0.plusSeconds(4));
        assertThat(store.suggestions(FeedStore.like("java"), "java", 10)).containsExactly("Java", "Learn Java",
                "Java streams in depth");
        assertThat(store.suggestions(FeedStore.like("java"), "java", 2)).hasSize(2);
    }

    @Test
    void aVendorWithoutACopyYetHasAnEmptyChannelName() {
        UUID video = video(UUID.randomUUID(), UUID.randomUUID(), "AVAILABLE", T0);
        assertThat(store.latest(null, 1)).singleElement().satisfies(c -> {
            assertThat(c.id()).isEqualTo(video);
            assertThat(c.channelName()).isEmpty();
        });
    }
}
