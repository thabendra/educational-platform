package com.sparta.video.myvideos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.common.v1.OffsetPageRequest;
import com.sparta.contracts.video.v1.MyVideo;
import com.sparta.contracts.video.v1.MyVideoPage;
import com.sparta.contracts.video.v1.MyVideosRequest;
import com.sparta.contracts.video.v1.SuggestionsResponse;
import com.sparta.contracts.video.v1.TextRequest;
import com.sparta.contracts.video.v1.VideoStatus;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.video.VideoApplication;
import com.sparta.video.grpc.VideoGrpcService;

import io.grpc.stub.StreamObserver;

/**
 * ListMyVideos and MyVideoSuggestions on PostgreSQL (VID-08, AC-1 to AC-5): the service called as GraphQL calls it,
 * for the user in the caller context.
 */
@Testcontainers
class MyVideosTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    static JdbcTemplate sql;
    static VideoGrpcService service;
    static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    @BeforeAll
    static void migrate() {
        SpringApplication.run(VideoApplication.class, "--sparta.migrate-only=true",
                "--spring.cloud.aws.region.static=", "--spring.cloud.aws.endpoint=",
                "--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());
        sql = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
        service = new VideoGrpcService(new MyVideosStore(sql), ListSettingsTest.defaults(),
                new com.sparta.video.watch.WatchAccess(new com.sparta.video.watch.WatchStore(sql)), null, null, null, null, null);
    }

    /** A video of {@code vendor}, uploaded {@code minutesAgo} before NOW. */
    static UUID video(UUID vendor, String status, String title, int minutesAgo) {
        UUID id = UUID.randomUUID();
        boolean shown = !status.equals("PREPARING") && !status.startsWith("UPLOAD");
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height, created_at, published_at, thumbnail_key, rejected_reason, view_count,"
                + " like_count) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 1280, 720, ?, ?, ?, ?, 7, 3)", id, vendor, status, title,
                "About " + title, id.toString(), id.toString(), Timestamp.from(NOW.minusSeconds(60L * minutesAgo)),
                status.equals("AVAILABLE") ? Timestamp.from(NOW) : null,
                shown ? "thumbnails/" + id + "/1.jpg" : null,
                status.equals("REJECTED") || status.equals("DELETE_FAILED") ? "Reason of " + title : null);
        return id;
    }

    static <T> T call(UUID user, String role, Consumer<StreamObserver<T>> method) {
        List<T> answers = new ArrayList<>();
        CallerContext.of(user == null ? null : user.toString(), role, null).run(() -> method.accept(
                new StreamObserver<T>() {
                    @Override
                    public void onNext(T value) {
                        answers.add(value);
                    }

                    @Override
                    public void onError(Throwable t) {
                        throw new AssertionError(t);
                    }

                    @Override
                    public void onCompleted() {
                        // one answer
                    }
                }));
        assertThat(answers).hasSize(1);
        return answers.get(0);
    }

    static MyVideoPage list(UUID vendor, String search, int page, int size) {
        MyVideosRequest request = MyVideosRequest.newBuilder().setSearch(search)
                .setPage(OffsetPageRequest.newBuilder().setPage(page).setPageSize(size)).build();
        return call(vendor, "VENDOR", reply -> service.listMyVideos(request, reply));
    }

    static List<String> suggest(UUID vendor, String text) {
        SuggestionsResponse answer = call(vendor, "VENDOR",
                reply -> service.myVideoSuggestions(TextRequest.newBuilder().setText(text).build(), reply));
        return answer.getTitlesList();
    }

    static ErrorCode refused(Runnable call) {
        return catchThrowableOfType(SpartaException.class, call::run).code();
    }

    @Test
    void ac1_onlyMine_newestUploadFirst_20APage() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        for (int i = 0; i < 25; i++) {
            video(a, "AVAILABLE", "A video " + i, i);
        }
        video(b, "AVAILABLE", "B video", 0);

        MyVideoPage first = list(a, "", 0, 0);
        assertThat(first.getItemsList()).hasSize(20).extracting(MyVideo::getTitle).startsWith("A video 0",
                "A video 1").endsWith("A video 19").noneMatch(title -> title.startsWith("B"));
        assertThat(first.getPageInfo().getPage()).isEqualTo(1);
        assertThat(first.getPageInfo().getPageSize()).isEqualTo(20);
        assertThat(first.getPageInfo().getTotalItems()).isEqualTo(25);
        assertThat(first.getPageInfo().getTotalPages()).isEqualTo(2);
        assertThat(list(a, "", 2, 0).getItemsList()).extracting(MyVideo::getTitle).containsExactly("A video 20",
                "A video 21", "A video 22", "A video 23", "A video 24");
        assertThat(list(a, "", 3, 0).getItemsList()).as("past the end").isEmpty();
        assertThat(list(a, "", 3, 0).getPageInfo().getTotalItems()).isEqualTo(25);
        assertThat(list(a, "", 2, 10).getItemsList()).hasSize(10).first().extracting(MyVideo::getTitle)
                .isEqualTo("A video 10");
        assertThat(list(b, "", 1, 20).getItemsList()).extracting(MyVideo::getTitle).containsExactly("B video");
    }

    @Test
    void ac2_ac5_theStatusesAVendorSees_andTheRow() {
        UUID a = UUID.randomUUID();
        UUID preparing = video(a, "PREPARING", "Preparing", 1);
        UUID available = video(a, "AVAILABLE", "Available", 2);
        video(a, "DELETE_FAILED", "Delete failed", 3);
        video(a, "REJECTED", "Rejected", 4);
        for (String hidden : List.of("UPLOADING", "UPLOAD_ENDED", "DELETING", "DELETED")) {
            video(a, hidden, hidden, 5);
        }

        List<MyVideo> items = list(a, "", 1, 0).getItemsList();
        assertThat(items).extracting(MyVideo::getStatus).containsExactly(VideoStatus.PREPARING,
                VideoStatus.AVAILABLE, VideoStatus.DELETE_FAILED, VideoStatus.REJECTED);
        assertThat(items.get(3).getRejectedReason()).isEqualTo("Reason of Rejected");
        assertThat(items.get(2).hasRejectedReason()).as("only REJECTED shows its reason").isFalse();

        MyVideo first = items.get(0);
        assertThat(first.getId()).isEqualTo(preparing.toString());
        assertThat(first.getThumbnailUrl()).as("none while PREPARING").isEmpty();
        assertThat(first.hasPublishedAt()).isFalse();
        MyVideo shown = items.get(1);
        assertThat(shown.getId()).isEqualTo(available.toString());
        assertThat(shown.getThumbnailUrl()).isEqualTo("https://media.sparta.example/thumbnails/" + available
                + "/1.jpg");
        assertThat(shown.getDescription()).as("AC-5: the full description").isEqualTo("About Available");
        assertThat(shown.getUploadedAt().getSeconds()).isEqualTo(NOW.minusSeconds(120).getEpochSecond());
        assertThat(shown.getPublishedAt().getSeconds()).isEqualTo(NOW.getEpochSecond());
        assertThat(shown.getViewCount()).isEqualTo(7);
        assertThat(shown.getLikeCount()).isEqualTo(3);
    }

    @Test
    void ac3_searchByPartOfTheTitle_ignoringCapitals() {
        UUID a = UUID.randomUUID();
        video(a, "AVAILABLE", "Intro to C Sharp", 1);
        video(a, "AVAILABLE", "Java INTRO", 2);
        video(a, "AVAILABLE", "Spring Boot", 3);
        video(a, "AVAILABLE", "100% off_road", 4);
        video(UUID.randomUUID(), "AVAILABLE", "Intro of another vendor", 0);

        MyVideoPage found = list(a, "  intro ", 1, 0);
        assertThat(found.getItemsList()).extracting(MyVideo::getTitle).containsExactly("Intro to C Sharp",
                "Java INTRO");
        assertThat(found.getPageInfo().getTotalItems()).isEqualTo(2);
        assertThat(list(a, "%", 1, 0).getItemsList()).as("% matches only itself").extracting(MyVideo::getTitle)
                .containsExactly("100% off_road");
        assertThat(list(a, "of_", 1, 0).getItemsList()).as("_ matches only itself (a wildcard would find off)")
                .isEmpty();
        assertThat(list(a, "f_r", 1, 0).getItemsList()).extracting(MyVideo::getTitle).containsExactly("100% off_road");
        assertThat(list(a, "nothing like it", 1, 0).getPageInfo().getTotalPages()).isZero();
    }

    @Test
    void ac4_atMostTenSuggestions_closestFirst() {
        UUID a = UUID.randomUUID();
        for (int i = 0; i < 30; i++) {
            video(a, "AVAILABLE", "Lesson int " + i, i);
        }
        video(a, "AVAILABLE", "int", 31);
        video(a, "DELETING", "int going", 32);

        List<String> titles = suggest(a, "INT");
        assertThat(titles).hasSize(10).doesNotHaveDuplicates().allMatch(t -> t.toLowerCase().contains("int"))
                .doesNotContain("int going");
        assertThat(titles.get(0)).as("the closest").isEqualTo("int");
        assertThat(suggest(a, "  ")).as("blank: nothing").isEmpty();
        assertThat(suggest(UUID.randomUUID(), "int")).isEmpty();
    }

    @Test
    void onlyAVendor_andTheInputRules() {
        UUID a = UUID.randomUUID();
        MyVideosRequest request = MyVideosRequest.getDefaultInstance();
        assertThat(refused(() -> MyVideosTest.<MyVideoPage>call(null, null, reply -> service.listMyVideos(request, reply))))
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(refused(() -> MyVideosTest.<MyVideoPage>call(a, "CUSTOMER", reply -> service.listMyVideos(request, reply))))
                .isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(refused(() -> MyVideosTest.<SuggestionsResponse>call(a, "SUPER_ADMIN", reply -> service.myVideoSuggestions(
                TextRequest.newBuilder().setText("x").build(), reply)))).isEqualTo(ErrorCode.FORBIDDEN);

        assertThat(refused(() -> list(a, "x".repeat(101), 1, 0))).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(list(a, "x".repeat(100), 1, 0).getItemsList()).isEmpty();
        assertThat(refused(() -> suggest(a, "x".repeat(101)))).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(refused(() -> list(a, "", -1, 0))).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(refused(() -> list(a, "", 1, -1))).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(refused(() -> list(a, "", 1, 101))).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(list(a, "", 1, 100).getPageInfo().getPageSize()).isEqualTo(100);
        assertThat(list(a, "", Integer.MAX_VALUE, 100).getItemsList()).as("no overflow").isEmpty();

        SpartaException field = catchThrowableOfType(SpartaException.class, () -> list(a, "", 1, 101));
        assertThat(field.field()).isEqualTo("page_size");
        assertThat(MyVideosStore.like("a\\b%c_d")).isEqualTo("a\\\\b\\%c\\_d");
    }
}
