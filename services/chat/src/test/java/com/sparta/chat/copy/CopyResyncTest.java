package com.sparta.chat.copy;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.AccountSyncItem;
import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.AccountSyncServiceGrpc;
import com.sparta.contracts.common.v1.Role;
import com.sparta.contracts.common.v1.SyncPageRequest;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.contracts.video.v1.VideoStatus;
import com.sparta.contracts.video.v1.VideoSyncItem;
import com.sparta.contracts.video.v1.VideoSyncPage;
import com.sparta.contracts.video.v1.VideoSyncServiceGrpc;
import com.sparta.chat.TestAws;
import com.sparta.chat.TestSync;
import com.sparta.platform.copy.SyncPage;
import com.sparta.platform.grpc.client.GrpcClients;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The resyncs (CHT-01 AC-5): Chat starts with empty copies; a stand-in Account holds 600 accounts of every role
 * and a stand-in Video 600 videos, AVAILABLE and DELETED. The start-up resyncs page through both sync calls and write
 * every row at the owner's version plus 1, the channel name at Video's own version. Plus the page mapping.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(CopyResyncTest.StandIns.class)
class CopyResyncTest {

    static final int ROWS = 600;
    static final List<AccountSyncItem> ACCOUNTS = accounts();
    static final List<VideoSyncItem> VIDEOS = videos();

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    static final GrpcStub ACCOUNT = GrpcStub.of(AccountSyncServiceGrpc.class)
            .answer(AccountSyncServiceGrpc.getListAccountsForSyncMethod(), CopyResyncTest::accountPage);
    static final GrpcStub VIDEO = GrpcStub.of(VideoSyncServiceGrpc.class)
            .answer(VideoSyncServiceGrpc.getListVideosForSyncMethod(), CopyResyncTest::videoPage);

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
        registry.add("sparta.copy.resync-pause-ms", () -> "0");
    }

    @AfterAll
    static void close() {
        ACCOUNT.close();
        VIDEO.close();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StandIns {

        /** The app's client, with caller chat's real policies, on the stand-ins' channels. */
        @Bean(destroyMethod = "close")
        GrpcClients grpcClientsToTheStandIns(MeterRegistry meters) {
            return TestSync.answering(ACCOUNT, VIDEO, meters);
        }
    }

    @Autowired
    JdbcTemplate sql;

    @Test
    void ac5_emptyCopiesAreFilledAtStartUp_fromBothSyncCalls() throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while ((count("user_copy") < ROWS || count("video_copy") < ROWS) && System.nanoTime() < end) {
            Thread.sleep(200);
        }

        assertThat(count("user_copy")).isEqualTo(ROWS);
        assertThat(count("video_copy")).isEqualTo(ROWS);
        assertThat(ACCOUNT.requests(AccountSyncServiceGrpc.getListAccountsForSyncMethod())).hasSizeGreaterThan(1);
        assertThat(VIDEO.requests(VideoSyncServiceGrpc.getListVideosForSyncMethod())).hasSizeGreaterThan(1);

        AccountSyncItem account = ACCOUNTS.get(3);
        assertThat(sql.queryForMap("SELECT * FROM user_copy WHERE user_id = ?", UUID.fromString(account.getUserId())))
                .containsEntry("role", account.getRole().name()).containsEntry("version", account.getVersion() + 1)
                .containsEntry("status_version", account.getVersion() + 1);
        assertThat(sql.queryForObject("SELECT count(*) FROM user_copy WHERE status = 'DELETED'", Long.class))
                .isEqualTo(ROWS / 10);
        assertThat(sql.queryForObject("SELECT count(*) FROM user_copy WHERE status = 'SUSPENDED'", Long.class))
                .isZero();

        VideoSyncItem video = VIDEOS.get(5);
        assertThat(sql.queryForMap("SELECT * FROM video_copy WHERE video_id = ?", UUID.fromString(video.getVideoId())))
                .containsEntry("title", video.getTitle()).containsEntry("thumb_key", video.getThumbKey())
                .containsEntry("version", video.getVersion() + 1).containsEntry("details_version", video.getVersion() + 1)
                .containsEntry("channel_name", video.getChannelName())
                .containsEntry("channel_name_version", video.getChannelNameVersion());
        assertThat(sql.queryForObject("SELECT count(*) FROM video_copy WHERE status = 'DELETED'", Long.class))
                .isEqualTo(ROWS / 4);
    }

    @Test
    void anAccountPage_isTwoRowsPerAccount_invitedIsActive_removedIsDeleted() {
        UUID kim = UUID.randomUUID();
        UUID mia = UUID.randomUUID();
        AccountSyncPage page = AccountSyncPage.newBuilder()
                .addItems(AccountSyncItem.newBuilder().setUserId(kim.toString()).setRole(Role.VENDOR)
                        .setStatus(AccountStatus.INVITED).setVendorName("Kim Films").setVersion(0))
                .addItems(AccountSyncItem.newBuilder().setUserId(mia.toString()).setRole(Role.CUSTOMER)
                        .setStatus(AccountStatus.REMOVED).setUsername("mia_k").setFirstName("Mia").setVersion(3))
                .setNextAfterId("next").build();

        SyncPage rows = CopySync.users(page);

        assertThat(rows.nextAfterId()).isEqualTo("next");
        assertThat(rows.rows()).containsExactly(
                new SyncPage.Row("profile", kim, profile("VENDOR", null, null, null), 1),
                new SyncPage.Row("status", kim, Map.of("status", "ACTIVE"), 1),
                new SyncPage.Row("profile", mia, profile("CUSTOMER", "mia_k", "Mia", null), 4),
                new SyncPage.Row("status", mia, Map.of("status", "DELETED"), 4));
    }

    @Test
    void aVideoPage_isTheVideoItsDetailsThenItsChannel_skipsOtherStatuses_andAChannelVersion0() {
        UUID kim = UUID.randomUUID();
        UUID intro = UUID.randomUUID();
        UUID gone = UUID.randomUUID();
        VideoSyncPage page = VideoSyncPage.newBuilder()
                .addItems(VideoSyncItem.newBuilder().setVideoId(intro.toString()).setVendorId(kim.toString())
                        .setStatus(VideoStatus.AVAILABLE).setTitle("Intro").setThumbKey("thumbnails/i/4.jpg")
                        .setVersion(4).setChannelName("Kim Films")
                        .setChannelNameVersion(2))
                .addItems(VideoSyncItem.newBuilder().setVideoId(gone.toString()).setVendorId(kim.toString())
                        .setStatus(VideoStatus.DELETED).setTitle("Old").setVersion(9).setChannelNameVersion(0))
                .addItems(VideoSyncItem.newBuilder().setVideoId(UUID.randomUUID().toString())
                        .setVendorId(kim.toString()).setStatus(VideoStatus.PREPARING).setVersion(1))
                .build();

        SyncPage rows = CopySync.videos(page);

        assertThat(rows.rows()).containsExactly(
                new SyncPage.Row("video", intro, video(kim, "AVAILABLE"), 5),
                new SyncPage.Row("details", intro, details("Intro", "thumbnails/i/4.jpg"), 5),
                new SyncPage.Row("channel", intro, Map.of("channel_name", "Kim Films"), 2),
                new SyncPage.Row("video", gone, video(kim, "DELETED"), 10),
                new SyncPage.Row("details", gone, details("Old", null), 10));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private long count(String table) {
        return sql.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private static Map<String, Object> profile(String role, String username, String first, String last) {
        Map<String, Object> values = new HashMap<>();
        values.put("role", role);
        values.put("username", username);
        values.put("first_name", first);
        values.put("last_name", last);
        return values;
    }

    private static Map<String, Object> video(UUID vendor, String status) {
        Map<String, Object> values = new HashMap<>();
        values.put("vendor_id", vendor);
        values.put("status", status);
        return values;
    }

    private static Map<String, Object> details(String title, String thumbKey) {
        Map<String, Object> values = new HashMap<>();
        values.put("title", title);
        values.put("thumb_key", thumbKey);
        return values;
    }

    /** 600 accounts: customers, vendors (every third, some INVITED) and a few Super Admins; every 10th removed. */
    private static List<AccountSyncItem> accounts() {
        List<AccountSyncItem> all = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            Role role = i % 100 == 1 ? Role.SUPER_ADMIN : i % 3 == 0 ? Role.VENDOR : Role.CUSTOMER;
            AccountSyncItem.Builder item = AccountSyncItem.newBuilder().setUserId(id(i)).setRole(role)
                    .setStatus(i % 10 == 0 ? AccountStatus.REMOVED : i % 7 == 0 ? AccountStatus.INVITED
                            : AccountStatus.ACTIVE)
                    .setVersion(i % 5);
            if (role == Role.VENDOR) {
                item.setVendorName("Channel " + i);
            } else if (role == Role.CUSTOMER) {
                item.setUsername("user_" + i).setFirstName("First" + i).setLastName("Last" + i);
            }
            all.add(item.build());
        }
        return all;
    }

    /** 600 videos, every fourth DELETED. */
    private static List<VideoSyncItem> videos() {
        List<VideoSyncItem> all = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            all.add(VideoSyncItem.newBuilder().setVideoId(id(50_000 + i)).setVendorId(id(i - i % 3))
                    .setStatus(i % 4 == 0 ? VideoStatus.DELETED : VideoStatus.AVAILABLE).setTitle("Video " + i)
                    .setThumbKey("thumbnails/" + id(50_000 + i) + "/1.jpg")
                    .setVersion(i % 9).setChannelName("Channel " + (i - i % 3)).setChannelNameVersion(1 + i % 4)
                    .build());
        }
        return all;
    }

    private static String id(int n) {
        return String.format("00000000-0000-4000-8000-%012d", n);
    }

    private static AccountSyncPage accountPage(SyncPageRequest request) {
        List<AccountSyncItem> after = ACCOUNTS.stream()
                .filter(a -> request.getAfterId().isEmpty() || a.getUserId().compareTo(request.getAfterId()) > 0)
                .limit(request.getPageSize()).toList();
        boolean last = after.isEmpty() || after.getLast() == ACCOUNTS.getLast();
        return AccountSyncPage.newBuilder().addAllItems(after)
                .setNextAfterId(last ? "" : after.getLast().getUserId()).build();
    }

    private static VideoSyncPage videoPage(SyncPageRequest request) {
        List<VideoSyncItem> after = VIDEOS.stream()
                .filter(v -> request.getAfterId().isEmpty() || v.getVideoId().compareTo(request.getAfterId()) > 0)
                .limit(request.getPageSize()).toList();
        boolean last = after.isEmpty() || after.getLast() == VIDEOS.getLast();
        return VideoSyncPage.newBuilder().addAllItems(after)
                .setNextAfterId(last ? "" : after.getLast().getVideoId()).build();
    }
}
