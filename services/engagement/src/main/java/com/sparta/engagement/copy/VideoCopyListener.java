package com.sparta.engagement.copy;

import static com.sparta.engagement.copy.EngagementCopies.AVAILABLE;
import static com.sparta.engagement.copy.EngagementCopies.CHANNEL;
import static com.sparta.engagement.copy.EngagementCopies.VIDEO;
import static com.sparta.engagement.copy.EngagementCopies.VIDEO_COPY;
import static com.sparta.engagement.copy.EngagementCopies.version;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.contracts.events.VideoPublished;
import com.sparta.contracts.events.VideoUpdated;
import com.sparta.platform.copy.Copies;
import com.sparta.platform.listener.SpartaListener;

/**
 * Keeps video_copy current from Video's events on sparta-engagement--video-events (ENG-01, §5.13, PLT-06):
 * <pre>
 * video.published  video group AVAILABLE (vendor, title), then the channel name at its own version
 * video.updated    the title, on a video already copied (no sender in v1)
 * video.deleted    status DELETED (the marked-gone record against the like race; made if missing)
 * </pre>
 * The video group at Video's version plus 1; the channel name at video.published's channelNameVersion as it is (D200
 * a). A late video.published after video.deleted has a lower version and changes nothing. No dedupe (PLT-05).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class VideoCopyListener {

    static final String QUEUE = "sparta-engagement--video-events";
    private static final String CURRENT = "SELECT vendor_id, status FROM video_copy WHERE video_id = ? FOR UPDATE";

    private final Copies copies;
    private final JdbcTemplate sql;

    VideoCopyListener(Copies copies, JdbcTemplate sql) {
        this.copies = copies;
        this.sql = sql;
    }

    @SpartaListener(queue = QUEUE, type = "video.published", dedupe = false)
    void onPublished(Envelope<VideoPublished> envelope) {
        VideoPublished payload = envelope.payload();
        copies.apply(VIDEO_COPY, VIDEO, payload.videoId(), video(payload.vendorId(), AVAILABLE, payload.title()),
                version(envelope.aggregateVersion()), envelope.occurredAt());
        channel(copies, payload.videoId(), payload.channelName(), payload.channelNameVersion());
    }

    /**
     * A title change (no sender in v1, handled anyway). The video group is written whole, so the row's vendor and
     * status are read under its lock and written back with the new title. A video not copied yet is left alone: its
     * video.published carries the title.
     */
    @SpartaListener(queue = QUEUE, type = "video.updated", dedupe = false)
    void onUpdated(Envelope<VideoUpdated> envelope) {
        VideoUpdated payload = envelope.payload();
        List<Map<String, Object>> rows = sql.queryForList(CURRENT, payload.videoId());
        if (rows.isEmpty()) {
            return;
        }
        Map<String, Object> row = rows.getFirst();
        copies.apply(VIDEO_COPY, VIDEO, payload.videoId(), video((UUID) row.get("vendor_id"),
                (String) row.get("status"), payload.title()), version(envelope.aggregateVersion()),
                envelope.occurredAt());
    }

    @SpartaListener(queue = QUEUE, type = "video.deleted", dedupe = false)
    void onDeleted(Envelope<VideoDeleted> envelope) {
        copies.markDeleted(VIDEO_COPY, VIDEO, envelope.payload().videoId(), version(envelope.aggregateVersion()),
                envelope.occurredAt());
    }

    /** The video group, whole. */
    static Map<String, Object> video(UUID vendorId, String status, String title) {
        Map<String, Object> values = new HashMap<>();
        values.put("vendor_id", vendorId);
        values.put("status", status);
        values.put("title", title);
        return values;
    }

    /**
     * The channel name on the row, at Video's version of it. Version 0 means Video had no copy of the vendor's name
     * yet: nothing to set (Copies refuses 0); the next rename or the resync brings it.
     */
    static void channel(Copies copies, UUID videoId, String channelName, long channelNameVersion) {
        if (channelNameVersion > 0) {
            Map<String, Object> values = new HashMap<>();
            values.put("channel_name", channelName);
            copies.applyToRow(VIDEO_COPY, CHANNEL, videoId, values, channelNameVersion);
        }
    }
}
