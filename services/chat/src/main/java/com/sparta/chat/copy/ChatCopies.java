package com.sparta.chat.copy;

import com.sparta.platform.copy.CopyTable;

/**
 * Chat's read-only copies (CHT-01, §8.10, PLT-06), written only by {@link AccountCopyListener},
 * {@link VideoCopyListener}, {@link CopySync} and, for video_copy, the GetVideoSummary answers of CHT-06 and CHT-07;
 * feature code only reads them.
 *
 * <pre>
 * user_copy   profile  (role, username, first_name, last_name; version)         Account's version + 1
 *             status   (status; status_version)                                Account's version + 1
 * video_copy  video    (vendor_id, status; version)                            Video's version + 1
 *             details  (title, thumb_key; details_version)                     Video's version + 1
 *             channel  (channel_name; channel_name_version), every row of the vendor   Account's version + 1
 * </pre>
 * One group per thing an event carries (D203 a, D204 a): a rename has no status, video.updated only the details, so a
 * late event never undoes a newer one in another group. DELETED rows stay: they block late events and the
 * add-to-room race (§5.10).
 */
public final class ChatCopies {

    public static final String PROFILE = "profile";
    public static final String STATUS = "status";
    public static final String VIDEO = "video";
    public static final String DETAILS = "details";
    public static final String CHANNEL = "channel";

    public static final String ACTIVE = "ACTIVE";
    public static final String SUSPENDED = "SUSPENDED";
    public static final String AVAILABLE = "AVAILABLE";

    public static final CopyTable USER_COPY = CopyTable.builder("user_copy").key("user_id")
            .group(PROFILE, "version", "role", "username", "first_name", "last_name")
            .group(STATUS, "status_version", "status")
            .statusColumn("status")
            .build();

    public static final CopyTable VIDEO_COPY = CopyTable.builder("video_copy").key("video_id")
            .group(VIDEO, "version", "vendor_id", "status")
            .group(DETAILS, "details_version", "title", "thumb_key")
            .groupBy(CHANNEL, "channel_name_version", "vendor_id", "channel_name")
            .statusColumn("status")
            .build();

    /**
     * The version a group is written with: the owner's row version plus 1, for the events and the resyncs alike
     * (D203 a). The owners start a row at version 0, but a copy's versions start at 1 (PLT-06). Not for the channel
     * name: Video's channelNameVersion is its vendor_copy.name_version, already Account's plus 1, the same scale as
     * {@code version(account.renamed)}.
     */
    public static long version(long ownerVersion) {
        return ownerVersion + 1;
    }

    private ChatCopies() {
    }
}
