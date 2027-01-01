package com.sparta.chat.copy;

import static com.sparta.chat.copy.ChatCopies.AVAILABLE;
import static com.sparta.chat.copy.ChatCopies.CHANNEL;
import static com.sparta.chat.copy.ChatCopies.DETAILS;
import static com.sparta.chat.copy.ChatCopies.VIDEO;
import static com.sparta.chat.copy.ChatCopies.VIDEO_COPY;
import static com.sparta.chat.copy.ChatCopies.version;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.contracts.events.VideoPublished;
import com.sparta.contracts.events.VideoUpdated;
import com.sparta.platform.copy.Copies;
import com.sparta.platform.listener.SpartaListener;

/**
 * Keeps video_copy current from Video's events on sparta-chat--video-events (CHT-01, §8.10, PLT-06):
 * <pre>
 * video.published  video group AVAILABLE (vendor), details (title, thumb_key), then the channel name
 * video.updated    details only (CR-04); before the publish it makes a row with no status, which is not Available
 * video.deleted    status DELETED (the marked-gone record against the add-to-room race, §5.10; made if missing)
 *                                                                          (CHT-17 adds: the room's read-only week)
 * </pre>
 * The video and details groups at Video's version plus 1; the channel name at video.published's channelNameVersion
 * as it is (D203 a, D204 a). A late video.published after video.deleted, or a late video.updated, has a lower
 * version in its group and changes nothing. No dedupe (PLT-05).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class VideoCopyListener {

    static final String QUEUE = "sparta-chat--video-events";

    private final Copies copies;

    VideoCopyListener(Copies copies) {
        this.copies = copies;
    }

    @SpartaListener(queue = QUEUE, type = "video.published", dedupe = false)
    void onPublished(Envelope<VideoPublished> envelope) {
        VideoPublished payload = envelope.payload();
        long version = version(envelope.aggregateVersion());
        copies.apply(VIDEO_COPY, VIDEO, payload.videoId(), video(payload.vendorId(), AVAILABLE), version,
                envelope.occurredAt());
        copies.apply(VIDEO_COPY, DETAILS, payload.videoId(), details(payload.title(), payload.thumbKey()), version,
                envelope.occurredAt());
        channel(copies, payload.videoId(), payload.channelName(), payload.channelNameVersion());
    }

    @SpartaListener(queue = QUEUE, type = "video.updated", dedupe = false)
    void onUpdated(Envelope<VideoUpdated> envelope) {
        VideoUpdated payload = envelope.payload();
        copies.apply(VIDEO_COPY, DETAILS, payload.videoId(), details(payload.title(), payload.thumbKey()),
                version(envelope.aggregateVersion()), envelope.occurredAt());
    }

    @SpartaListener(queue = QUEUE, type = "video.deleted", dedupe = false)
    void onDeleted(Envelope<VideoDeleted> envelope) {
        copies.markDeleted(VIDEO_COPY, VIDEO, envelope.payload().videoId(), version(envelope.aggregateVersion()),
                envelope.occurredAt());
    }

    /** The video group, whole. */
    static Map<String, Object> video(UUID vendorId, String status) {
        Map<String, Object> values = new HashMap<>();
        values.put("vendor_id", vendorId);
        values.put("status", status);
        return values;
    }

    /** The details group, whole. */
    static Map<String, Object> details(String title, String thumbKey) {
        Map<String, Object> values = new HashMap<>();
        values.put("title", title);
        values.put("thumb_key", thumbKey);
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
