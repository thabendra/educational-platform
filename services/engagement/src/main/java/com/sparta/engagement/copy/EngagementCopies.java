package com.sparta.engagement.copy;

import com.sparta.platform.copy.CopyTable;

/**
 * Engagement's read-only copies (ENG-01, §8.9, PLT-06), written only by {@link AccountCopyListener},
 * {@link VideoCopyListener} and {@link CopySync}; feature code (ENG-02 to ENG-13) only reads them.
 *
 * <pre>
 * user_copy   profile  (role, username, first_name, last_name, vendor_name; version)   Account's version + 1
 *             status   (status; status_version)                                         Account's version + 1
 * video_copy  video    (vendor_id, status, title; version)                              Video's version + 1
 *             channel  (channel_name; channel_name_version), every row of the vendor    Account's version + 1
 * </pre>
 * One group per thing an event carries, so a late event never undoes a newer one in another group (D199 a): a
 * rename has no status, a suspension no names. Status: ACTIVE, SUSPENDED, DELETED (users); AVAILABLE, DELETED
 * (videos). DELETED rows stay: they block late events and late likes (§5.13).
 */
public final class EngagementCopies {

    public static final String PROFILE = "profile";
    public static final String STATUS = "status";
    public static final String VIDEO = "video";
    public static final String CHANNEL = "channel";

    public static final String ACTIVE = "ACTIVE";
    public static final String SUSPENDED = "SUSPENDED";
    public static final String AVAILABLE = "AVAILABLE";

    public static final CopyTable USER_COPY = CopyTable.builder("user_copy").key("user_id")
            .group(PROFILE, "version", "role", "username", "first_name", "last_name", "vendor_name")
            .group(STATUS, "status_version", "status")
            .statusColumn("status")
            .build();

    public static final CopyTable VIDEO_COPY = CopyTable.builder("video_copy").key("video_id")
            .group(VIDEO, "version", "vendor_id", "status", "title")
            .groupBy(CHANNEL, "channel_name_version", "vendor_id", "channel_name")
            .statusColumn("status")
            .build();

    /**
     * The version a group is written with: the owner's row version plus 1, for the events and the resyncs alike
     * (D200 a). The owners start a row at version 0, but a copy's versions start at 1 (PLT-06: the version columns
     * default to 0, and only a newer version writes). Not for the channel name: Video's channelNameVersion is its
     * vendor_copy.name_version, already Account's plus 1, the same scale as {@code version(account.renamed)}.
     */
    public static long version(long ownerVersion) {
        return ownerVersion + 1;
    }

    private EngagementCopies() {
    }
}
