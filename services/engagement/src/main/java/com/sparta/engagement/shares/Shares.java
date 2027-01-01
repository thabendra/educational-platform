package com.sparta.engagement.shares;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.contracts.events.EngagementVideoShared;
import com.sparta.contracts.events.EventTypes;
import com.sparta.engagement.friends.FriendStore;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.outbox.Outbox;

/**
 * Sharing a video with friends (ENG-12, FR-WT-15, FR-NT-10, NFR-DI-02). friendIds: 1 to engagement.share.max-friends
 * (20) UUIDs, none twice (refused, not merged, so the count the web app shows is exact), not me, else FIELD_INVALID
 * friendIds, before anything is read (D245 a). Then, in one transaction:
 *
 * <ol>
 *   <li>A click already done (rows for me and its idempotencyKey): its count, nothing checked, written or sent, so a
 *       retry after a timeout gets the first answer (D242 a). The key decides, whatever the rest of the request.</li>
 *   <li>The video's copy row FOR SHARE: AVAILABLE, else VIDEO_UNAVAILABLE (a delete marking it DELETED waits for this
 *       share, and ENG-13's clean-up in its transaction removes the rows).</li>
 *   <li>Every id a friend right now, their pairs FOR SHARE, else NOT_FRIENDS and nothing shared (D243 a). A suspended
 *       friend is still a friend; the notice waits for them (CR-07).</li>
 *   <li>One row per friend, ON CONFLICT DO NOTHING; one engagement.video_shared per new row in the outbox, the row
 *       its aggregate at version 1 (D244 a). Two same clicks at once: the second waits on shares_request_uk and
 *       inserts nothing.</li>
 * </ol>
 * The count is the click's rows after it.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class Shares {

    /** What a share did. */
    public enum Outcome { SHARED, REPEAT }

    /** The click's rows, and whether this call made them. */
    public record Result(long sharedWithCount, Outcome outcome) {
    }

    static final String AVAILABLE = "AVAILABLE";

    private final ShareStore store;
    private final FriendStore friends;
    private final Outbox outbox;
    private final int maxFriends;

    public Shares(ShareStore store, FriendStore friends, Outbox outbox, ShareSettings settings) {
        this.store = store;
        this.friends = friends;
        this.outbox = outbox;
        this.maxFriends = settings.maxFriends();
    }

    /** Shares the video with the friends; the key and the video id are UUIDs already. */
    @Transactional
    public Result share(UUID me, UUID key, UUID videoId, List<String> ids) {
        List<UUID> friendIds = friendIds(me, ids, maxFriends);
        long done = store.count(me, key);
        if (done > 0) {
            return new Result(done, Outcome.REPEAT);
        }
        ShareStore.Video video = store.lockVideo(videoId).filter(v -> AVAILABLE.equals(v.status()))
                .orElseThrow(() -> new SpartaException(ErrorCode.VIDEO_UNAVAILABLE));
        if (!store.lockFriends(me, friendIds).containsAll(friendIds)) {
            throw new SpartaException(ErrorCode.NOT_FRIENDS);
        }
        List<UUID> rowIds = new ArrayList<>();
        friendIds.forEach(friend -> rowIds.add(Ids.newId()));
        List<ShareStore.Row> rows = store.insert(me, videoId, key, rowIds, friendIds);
        if (!rows.isEmpty()) {
            String username = friends.username(me);
            String title = video.title() == null ? "" : video.title();
            for (ShareStore.Row row : rows) {
                outbox.add(EventTypes.ENGAGEMENT_VIDEO_SHARED, row.id(), 1,
                        new EngagementVideoShared(me, username, row.to(), videoId, title));
            }
        }
        return new Result(store.count(me, key), rows.isEmpty() ? Outcome.REPEAT : Outcome.SHARED);
    }

    /** The ids as UUIDs: 1 to {@code max}, each once, not me; else FIELD_INVALID friendIds. */
    static List<UUID> friendIds(UUID me, List<String> ids, int max) {
        if (ids.isEmpty() || ids.size() > max) {
            throw invalid();
        }
        List<UUID> parsed = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (String id : ids) {
            UUID friend;
            try {
                friend = UUID.fromString(id.strip());
            } catch (IllegalArgumentException e) {
                throw invalid();
            }
            if (friend.equals(me) || !seen.add(friend)) {
                throw invalid();
            }
            parsed.add(friend);
        }
        return parsed;
    }

    private static SpartaException invalid() {
        return new SpartaException(ErrorCode.FIELD_INVALID, "friendIds");
    }
}
