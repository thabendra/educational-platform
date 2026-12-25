package com.sparta.platform.copy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The version-checked upsert on a real PostgreSQL (PLT-06 AC-1 to AC-4, AC-6, AC-12), with the spec's test table:
 * test_copy (id, name, status, name_version, score, score_version, updated_at), two groups from two sources.
 */
@Testcontainers
class CopiesTest {

    private static final CopyTable TEST_COPY = CopyTable.builder("test_copy").key("id")
            .group("name", "name_version", "name", "status")
            .group("score", "score_version", "score")
            .statusColumn("status")
            .build();

    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("copies").withUsername("copies_migrator").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static final ExecutorService THREADS = Executors.newVirtualThreadPerTaskExecutor();

    SimpleMeterRegistry registry;
    Copies copies;
    UUID id;

    @BeforeAll
    static void migrate() {
        var result = Flyway.configure()
                .dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/copy", "classpath:db/test-copy")
                .load()
                .migrate();
        assertThat(result.migrations).extracting(m -> m.version).containsExactly("0.4", "1", "2");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
    }

    @AfterAll
    static void stopThreads() {
        THREADS.shutdownNow();
    }

    @BeforeEach
    void empty() {
        jdbc.update("DELETE FROM test_copy");
        jdbc.update("DELETE FROM test_video_copy");
        registry = new SimpleMeterRegistry();
        copies = new Copies(jdbc, registry, Clock.fixed(NOW, ZoneOffset.UTC));
        id = UUID.randomUUID();
    }

    // ── AC-1 to AC-4 ──────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void anEventIntoAnEmptyCopyCreatesTheRow() {   // AC-1
        assertThat(name("anna", 3)).isTrue();

        assertThat(row()).containsEntry("name", "anna").containsEntry("status", "ACTIVE")
                .containsEntry("name_version", 3L).containsEntry("score_version", 0L);
        assertThat(count("name", "applied")).isEqualTo(1);
    }

    @Test
    void anOlderOrTheSameVersionChangesNothingAndCountsAsStale() {   // AC-2
        name("anna", 5);

        assertThat(name("old", 4)).isFalse();
        assertThat(name("same", 5)).isFalse();

        assertThat(row()).containsEntry("name", "anna").containsEntry("name_version", 5L);
        assertThat(count("name", "stale")).isEqualTo(2);
    }

    @Test
    void anUpdateBeforeTheCreateKeepsTheUpdate() {   // AC-3
        assertThat(name("renamed", 6)).isTrue();
        assertThat(name("created", 1)).isFalse();

        assertThat(row()).containsEntry("name", "renamed").containsEntry("name_version", 6L);
    }

    @Test
    void theSecondGroupJoinsARowTheFirstGroupCreated() {   // AC-4
        assertThat(copies.apply(TEST_COPY, "score", id, Map.of("score", 42), 7, NOW)).isTrue();
        assertThat(row()).containsEntry("name", null).containsEntry("name_version", 0L).containsEntry("score", 42);

        assertThat(name("anna", 2)).isTrue();

        assertThat(row()).containsEntry("name", "anna").containsEntry("name_version", 2L)
                .containsEntry("score", 42).containsEntry("score_version", 7L);
    }

    @Test
    void eachGroupIsComparedOnlyWithItsOwnVersion() {
        name("anna", 9);

        assertThat(copies.apply(TEST_COPY, "score", id, Map.of("score", 1), 1, NOW)).isTrue();   // 1 > 0, not < 9

        assertThat(row()).containsEntry("score", 1).containsEntry("name_version", 9L);
    }

    @Test
    void aNullValueClearsItsColumn() {
        name("anna", 1);
        Map<String, Object> values = new HashMap<>();
        values.put("name", null);
        values.put("status", "ACTIVE");

        assertThat(copies.apply(TEST_COPY, "name", id, values, 2)).isTrue();

        assertThat(row()).containsEntry("name", null);
    }

    // ── AC-6: a delete keeps the row ──────────────────────────────────────────────────────────────────────────────

    @Test
    void aDeleteKeepsTheRowWithStatusDeletedAndItsOtherColumns() {   // AC-6
        name("anna", 3);
        copies.apply(TEST_COPY, "score", id, Map.of("score", 42), 1, NOW);

        assertThat(copies.markDeleted(TEST_COPY, "name", id, 4, NOW)).isTrue();

        assertThat(row()).containsEntry("status", Copies.DELETED).containsEntry("name", "anna")
                .containsEntry("name_version", 4L).containsEntry("score", 42);
    }

    @Test
    void aLateUpdateCannotBringADeletedRowBack() {
        name("anna", 3);
        copies.markDeleted(TEST_COPY, "name", id, 4, NOW);

        assertThat(name("anna", 3)).isFalse();
        assertThat(copies.markDeleted(TEST_COPY, "name", id, 4, NOW)).isFalse();   // the same delete twice

        assertThat(row()).containsEntry("status", Copies.DELETED);
    }

    @Test
    void aDeleteBeforeTheCreateLeavesADeletedRowTheCreateCannotUndo() {
        assertThat(copies.markDeleted(TEST_COPY, "name", id, 5, NOW)).isTrue();
        assertThat(name("anna", 1)).isFalse();

        assertThat(row()).containsEntry("status", Copies.DELETED).containsEntry("name", null);
    }

    // ── AC-12: the lag ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void anAppliedEventRecordsHowLongAgoItHappened() {   // AC-12
        copies.apply(TEST_COPY, "name", id, Map.of("name", "anna", "status", "ACTIVE"), 1, NOW.minusSeconds(90));

        DistributionSummary lag = registry.get("copy.apply.lag").tag("table", "test_copy").summary();
        assertThat(lag.count()).isEqualTo(1);
        assertThat(lag.totalAmount()).isEqualTo(90.0);
    }

    @Test
    void aStaleEventRecordsNoLagAndTheResyncNoneAtAll() {
        name("anna", 5);
        copies.apply(TEST_COPY, "name", id, Map.of("name", "old", "status", "ACTIVE"), 4, NOW.minusSeconds(30));
        copies.apply(TEST_COPY, "name", id, Map.of("name", "resync", "status", "ACTIVE"), 6);   // the resync's call

        assertThat(registry.get("copy.apply.lag").summary().count()).isEqualTo(1);   // only name("anna", 5)
    }

    @Test
    void anOwnerClockAheadOfOursCountsAsNoLag() {
        copies.apply(TEST_COPY, "name", id, Map.of("name", "anna", "status", "ACTIVE"), 1, NOW.plusSeconds(2));

        assertThat(registry.get("copy.apply.lag").summary().totalAmount()).isZero();
    }

    // ── The database decides ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    void theCopyTriggerSetsUpdatedAtOnEveryChange() throws InterruptedException {
        name("anna", 1);
        OffsetDateTime created = updatedAt();
        Thread.sleep(20);

        copies.apply(TEST_COPY, "score", id, Map.of("score", 1), 1, NOW);   // the second group: version stays 1

        assertThat(updatedAt()).isAfter(created);
    }

    @Test
    void manyPodsApplyingAtOnceLeaveTheNewestVersion() throws Exception {
        int pods = 16;
        CyclicBarrier start = new CyclicBarrier(pods);
        List<CompletableFuture<Boolean>> runs = new ArrayList<>();
        for (int version = 1; version <= pods; version++) {
            int v = version;
            runs.add(CompletableFuture.supplyAsync(() -> {
                await(start);
                return copies.apply(TEST_COPY, "name", id, Map.of("name", "v" + v, "status", "ACTIVE"), v, NOW);
            }, THREADS));
        }
        CompletableFuture.allOf(runs.toArray(CompletableFuture[]::new)).get();

        assertThat(row()).containsEntry("name", "v16").containsEntry("name_version", 16L);
        assertThat(count("name", "applied") + count("name", "stale")).isEqualTo(pods);
    }

    // ── A group keyed by another column (AC-5, AC-14) ─────────────────────────────────────────────────────────────

    private static final CopyTable VIDEO_COPY = CopyTable.builder("test_video_copy").key("video_id")
            .group("video", "version", "vendor_id", "status", "title")
            .groupBy("channel", "channel_name_version", "vendor_id", "channel_name")
            .statusColumn("status")
            .build();

    @Test
    void aRenameReachesEveryVideoOfTheVendorAndAnOlderOneNone() {   // AC-5
        UUID anna = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        List<UUID> annas = List.of(published(anna, "ChefAnna", 2), published(anna, "ChefAnna", 2), published(anna, "ChefAnna", 2));
        UUID bobs = published(bob, "BobBakes", 2);
        double appliedBefore = count(VIDEO_COPY, "channel", "applied");   // the 4 videos' own channel names

        assertThat(rename(anna, "AnnaCooks", 4)).isEqualTo(3);
        assertThat(rename(anna, "TooLate", 3)).isZero();

        annas.forEach(v -> assertThat(video(v)).containsEntry("channel_name", "AnnaCooks")
                .containsEntry("channel_name_version", 4L));
        assertThat(video(bobs)).containsEntry("channel_name", "BobBakes");   // another vendor's videos stay
        assertThat(count(VIDEO_COPY, "channel", "applied") - appliedBefore).isEqualTo(1);   // one event, counted once
        assertThat(count(VIDEO_COPY, "channel", "stale")).isEqualTo(1);
    }

    @Test
    void aVideoPublishedWithANewerChannelNameKeepsItWhenALateRenameArrives() {   // AC-14
        UUID anna = UUID.randomUUID();
        UUID old = published(anna, "ChefAnna", 3);
        UUID fresh = published(anna, "AnnaCooks", 5);   // video.published carried channelNameVersion 5

        assertThat(rename(anna, "Renamed4", 4)).isEqualTo(1);   // only the older row

        assertThat(video(fresh)).containsEntry("channel_name", "AnnaCooks").containsEntry("channel_name_version", 5L);
        assertThat(video(old)).containsEntry("channel_name", "Renamed4");
    }

    @Test
    void aRenameForAVendorWithoutVideosChangesNothing() {
        assertThat(rename(UUID.randomUUID(), "Nobody", 1)).isZero();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM test_video_copy", Integer.class)).isZero();
    }

    @Test
    void aRenameRecordsTheLagOnlyWhenARowChanged() {
        UUID anna = UUID.randomUUID();
        published(anna, "ChefAnna", 1);

        copies.applyByColumn(VIDEO_COPY, "channel", "vendor_id", anna, Map.of("channel_name", "A"), 2, NOW.minusSeconds(10));
        copies.applyByColumn(VIDEO_COPY, "channel", "vendor_id", anna, Map.of("channel_name", "B"), 2, NOW.minusSeconds(20));

        DistributionSummary lag = registry.get("copy.apply.lag").tag("table", "test_video_copy").summary();
        assertThat(lag.count()).isEqualTo(2);   // the video group's apply, and the first rename
        assertThat(lag.max()).isEqualTo(10.0);
    }

    @Test
    void applyToRowNeedsTheRowToExist() {
        assertThat(copies.applyToRow(VIDEO_COPY, "channel", UUID.randomUUID(), Map.of("channel_name", "x"), 1)).isFalse();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM test_video_copy", Integer.class)).isZero();
    }

    @Test
    void applyToRowKeepsANewerChannelName() {
        UUID video = published(UUID.randomUUID(), "AnnaCooks", 5);

        assertThat(copies.applyToRow(VIDEO_COPY, "channel", video, Map.of("channel_name", "Old"), 4)).isFalse();

        assertThat(video(video)).containsEntry("channel_name", "AnnaCooks");
    }

    @Test
    void aGroupIsAppliedByColumnOnlyThroughItsOwnKeyedByColumn() {
        UUID any = UUID.randomUUID();

        assertThatThrownBy(() -> copies.applyByColumn(VIDEO_COPY, "channel", "status", any, Map.of("channel_name", "x"), 1, NOW))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("keyed by vendor_id, not status");
        assertThatThrownBy(() -> copies.applyByColumn(VIDEO_COPY, "video", "vendor_id", any,
                Map.of("vendor_id", any, "status", "AVAILABLE", "title", "t"), 1, NOW))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("found by the key video_id");
        assertThatThrownBy(() -> copies.applyToRow(VIDEO_COPY, "video", any,
                Map.of("vendor_id", any, "status", "AVAILABLE", "title", "t"), 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("found by the key video_id");
        assertThatThrownBy(() -> copies.applyByColumn(VIDEO_COPY, "channel", "vendor_id", any, Map.of(), 1, NOW))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("missing [channel_name]");
        assertThatThrownBy(() -> copies.applyByColumn(VIDEO_COPY, "channel", "vendor_id", any, Map.of("channel_name", "x"), 0, NOW))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("they start at 1");
    }

    /** What the video.published handler does: the video group, then the channel name it carries (AC-14). */
    private UUID published(UUID vendor, String channelName, long channelNameVersion) {
        UUID video = UUID.randomUUID();
        copies.apply(VIDEO_COPY, "video", video, Map.of("vendor_id", vendor, "status", "AVAILABLE", "title", "t"), 1, NOW);
        copies.applyToRow(VIDEO_COPY, "channel", video, Map.of("channel_name", channelName), channelNameVersion);
        return video;
    }

    private int rename(UUID vendor, String channelName, long version) {
        return copies.applyByColumn(VIDEO_COPY, "channel", "vendor_id", vendor, Map.of("channel_name", channelName),
                version, NOW);
    }

    private static Map<String, Object> video(UUID video) {
        return jdbc.queryForMap("SELECT channel_name, channel_name_version FROM test_video_copy WHERE video_id = ?", video);
    }

    private double count(CopyTable table, String group, String result) {
        var counter = registry.find("copy.apply").tag("table", table.name()).tag("group", group).tag("result", result)
                .counter();
        return counter == null ? 0 : counter.count();
    }

    // ── What apply refuses ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void aMissingColumnIsRefusedBecauseAnEventCarriesItsWholeGroup() {
        assertThatThrownBy(() -> copies.apply(TEST_COPY, "name", id, Map.of("name", "anna"), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("needs exactly [name, status]").hasMessageContaining("missing [status]");
    }

    @Test
    void aColumnOfAnotherGroupIsRefused() {
        assertThatThrownBy(() -> copies.apply(TEST_COPY, "score", id, Map.of("score", 1, "name", "x"), 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not in the group [name]");
    }

    @Test
    void versionZeroIsRefusedBecauseItIsWhatAMissingGroupHas() {
        assertThatThrownBy(() -> copies.apply(TEST_COPY, "score", id, Map.of("score", 1), 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("they start at 1");
    }

    @Test
    void aGroupWithoutTheStatusColumnCannotBeMarkedDeleted() {
        assertThatThrownBy(() -> copies.markDeleted(TEST_COPY, "score", id, 1, NOW))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("has no status column");
    }

    @Test
    void aGroupKeyedByAnotherColumnIsNotAppliedByKey() {
        CopyTable videoCopy = CopyTable.builder("video_copy").key("video_id")
                .group("video", "version", "vendor_id", "title")
                .groupBy("channel", "channel_name_version", "vendor_id", "channel_name")
                .build();

        assertThatThrownBy(() -> copies.apply(videoCopy, "channel", id, Map.of("channel_name", "x"), 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("apply it with applyByColumn");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────────────────────────────────────────

    private boolean name(String name, long version) {
        return copies.apply(TEST_COPY, "name", id, Map.of("name", name, "status", "ACTIVE"), version, NOW);
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT name, status, name_version, score, score_version FROM test_copy WHERE id = ?", id);
    }

    private OffsetDateTime updatedAt() {
        return jdbc.queryForObject("SELECT updated_at FROM test_copy WHERE id = ?", OffsetDateTime.class, id);
    }

    private double count(String group, String result) {
        var counter = registry.find("copy.apply").tag("table", "test_copy").tag("group", group).tag("result", result)
                .counter();
        return counter == null ? 0 : counter.count();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
