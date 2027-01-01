package com.sparta.chat.copy;

import static com.sparta.chat.copy.ChatCopies.ACTIVE;
import static com.sparta.chat.copy.ChatCopies.AVAILABLE;
import static com.sparta.chat.copy.ChatCopies.CHANNEL;
import static com.sparta.chat.copy.ChatCopies.DETAILS;
import static com.sparta.chat.copy.ChatCopies.PROFILE;
import static com.sparta.chat.copy.ChatCopies.STATUS;
import static com.sparta.chat.copy.ChatCopies.SUSPENDED;
import static com.sparta.chat.copy.ChatCopies.USER_COPY;
import static com.sparta.chat.copy.ChatCopies.VIDEO;
import static com.sparta.chat.copy.ChatCopies.VIDEO_COPY;
import static com.sparta.chat.copy.ChatCopies.version;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.AccountSyncItem;
import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.AccountSyncServiceGrpc;
import com.sparta.contracts.common.v1.SyncPageRequest;
import com.sparta.contracts.video.v1.VideoStatus;
import com.sparta.contracts.video.v1.VideoSyncItem;
import com.sparta.contracts.video.v1.VideoSyncPage;
import com.sparta.contracts.video.v1.VideoSyncServiceGrpc;
import com.sparta.platform.copy.Copies;
import com.sparta.platform.copy.ResyncJob;
import com.sparta.platform.copy.ResyncJobs;
import com.sparta.platform.copy.SyncPage;
import com.sparta.platform.grpc.client.GrpcClients;

/**
 * The resyncs of user_copy (Account's ListAccountsForSync, every role) and video_copy (Video's ListVideosForSync,
 * AVAILABLE and DELETED only) (CHT-01, PLT-06): at start-up when the copy is empty, weekly at
 * shared.copy.resync-weekly-cron, and on demand (POST /actuator/resync/&lt;table&gt; on the management port). Caller
 * chat's policies (client-policies.yaml: 5 s, 3 tries, RETRY_LATER: the run stops, the next one starts again). The
 * same rows and versions as the events, so a resync never overwrites a newer event; it never deletes a row.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class CopySync {

    @Bean
    ResyncJob userCopyResync(ResyncJobs resyncs, GrpcClients clients) {
        AccountSyncServiceGrpc.AccountSyncServiceBlockingStub account =
                clients.get(AccountSyncServiceGrpc.AccountSyncServiceBlockingStub.class);
        return resyncs.create(USER_COPY, (afterId, pageSize) -> users(account.listAccountsForSync(
                SyncPageRequest.newBuilder().setAfterId(afterId).setPageSize(pageSize).build())));
    }

    @Bean
    ResyncJob videoCopyResync(ResyncJobs resyncs, GrpcClients clients) {
        VideoSyncServiceGrpc.VideoSyncServiceBlockingStub video =
                clients.get(VideoSyncServiceGrpc.VideoSyncServiceBlockingStub.class);
        return resyncs.create(VIDEO_COPY, (afterId, pageSize) -> videos(video.listVideosForSync(
                SyncPageRequest.newBuilder().setAfterId(afterId).setPageSize(pageSize).build())));
    }

    /** One Account page as copy rows: the profile and the status of every account. */
    static SyncPage users(AccountSyncPage page) {
        List<SyncPage.Row> rows = new ArrayList<>();
        for (AccountSyncItem item : page.getItemsList()) {
            UUID id = UUID.fromString(item.getUserId());
            long version = version(item.getVersion());
            rows.add(new SyncPage.Row(PROFILE, id, AccountCopyListener.profile(role(item),
                    item.hasUsername() ? item.getUsername() : null,
                    item.hasFirstName() ? item.getFirstName() : null,
                    item.hasLastName() ? item.getLastName() : null), version));
            rows.add(new SyncPage.Row(STATUS, id, Map.of("status", status(item.getStatus())), version));
        }
        return new SyncPage(rows, page.getNextAfterId());
    }

    /** One Video page as copy rows: the video group, the details, then the channel name on that row. */
    static SyncPage videos(VideoSyncPage page) {
        List<SyncPage.Row> rows = new ArrayList<>();
        for (VideoSyncItem item : page.getItemsList()) {
            if (item.getStatus() != VideoStatus.AVAILABLE && item.getStatus() != VideoStatus.DELETED) {
                continue;   // Video sends only these two; anything else is never copied
            }
            UUID id = UUID.fromString(item.getVideoId());
            long version = version(item.getVersion());
            String status = item.getStatus() == VideoStatus.AVAILABLE ? AVAILABLE : Copies.DELETED;
            rows.add(new SyncPage.Row(VIDEO, id, VideoCopyListener.video(UUID.fromString(item.getVendorId()), status),
                    version));
            rows.add(new SyncPage.Row(DETAILS, id, VideoCopyListener.details(item.getTitle(),
                    item.getThumbKey().isEmpty() ? null : item.getThumbKey()), version));
            if (item.getChannelNameVersion() > 0) {
                Map<String, Object> channel = new HashMap<>();
                channel.put("channel_name", item.getChannelName());
                rows.add(new SyncPage.Row(CHANNEL, id, channel, item.getChannelNameVersion()));
            }
        }
        return new SyncPage(rows, page.getNextAfterId());
    }

    private static String role(AccountSyncItem item) {
        return switch (item.getRole()) {
            case CUSTOMER, VENDOR, SUPER_ADMIN -> item.getRole().name();
            default -> null;
        };
    }

    /** Chat treats an invited vendor as active (D203 a); a removed account is DELETED. */
    static String status(AccountStatus status) {
        return switch (status) {
            case INVITED, ACTIVE -> ACTIVE;
            case SUSPENDED -> SUSPENDED;
            case REMOVED -> Copies.DELETED;
            default -> throw new IllegalStateException("an account without a status in Account's sync page: " + status);
        };
    }
}
