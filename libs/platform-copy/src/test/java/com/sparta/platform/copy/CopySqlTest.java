package com.sparta.platform.copy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The statements built from a declaration (PLT-06 tests.unit: one-group and two-group copies). */
class CopySqlTest {

    private static final CopyTable USER_COPY = CopyTable.builder("user_copy").key("user_id")
            .group("user", "version", "username", "role", "status")
            .statusColumn("status")
            .build();

    private static final CopyTable VENDOR_COPY = CopyTable.builder("vendor_copy").key("vendor_id")
            .group("name", "name_version", "channel_name", "status")
            .group("subscribers", "subs_version", "subscribers")
            .statusColumn("status")
            .build();

    @Test
    void oneGroupUpsertOnlyAppliesANewerVersion() {
        assertThat(CopySql.upsert(USER_COPY, USER_COPY.group("user"))).isEqualTo(
                "INSERT INTO user_copy (user_id, username, role, status, version) VALUES (?, ?, ?, ?, ?)"
                        + " ON CONFLICT (user_id) DO UPDATE SET username = EXCLUDED.username, role = EXCLUDED.role,"
                        + " status = EXCLUDED.status, version = EXCLUDED.version"
                        + " WHERE user_copy.version < EXCLUDED.version");
    }

    @Test
    void eachGroupOfATwoGroupCopySetsOnlyItsColumnsAndComparesOnlyItsVersion() {
        assertThat(CopySql.upsert(VENDOR_COPY, VENDOR_COPY.group("subscribers"))).isEqualTo(
                "INSERT INTO vendor_copy (vendor_id, subscribers, subs_version) VALUES (?, ?, ?)"
                        + " ON CONFLICT (vendor_id) DO UPDATE SET subscribers = EXCLUDED.subscribers,"
                        + " subs_version = EXCLUDED.subs_version"
                        + " WHERE vendor_copy.subs_version < EXCLUDED.subs_version");
        assertThat(CopySql.upsert(VENDOR_COPY, VENDOR_COPY.group("name")))
                .contains("SET channel_name = EXCLUDED.channel_name, status = EXCLUDED.status,"
                        + " name_version = EXCLUDED.name_version")
                .endsWith("WHERE vendor_copy.name_version < EXCLUDED.name_version")
                .doesNotContain("subscribers");
    }

    @Test
    void aByColumnGroupUpdatesEveryRowOfThatValueWithAnOlderVersionAndNeverInserts() {
        CopyTable videoCopy = CopyTable.builder("video_copy").key("video_id")
                .group("video", "version", "vendor_id", "status", "title")
                .groupBy("channel", "channel_name_version", "vendor_id", "channel_name")
                .build();

        assertThat(CopySql.updateWhere(videoCopy, videoCopy.group("channel"), "vendor_id")).isEqualTo(
                "UPDATE video_copy SET channel_name = ?, channel_name_version = ?"
                        + " WHERE vendor_id = ? AND channel_name_version < ?");
        assertThat(CopySql.updateWhere(videoCopy, videoCopy.group("channel"), "video_id")).isEqualTo(
                "UPDATE video_copy SET channel_name = ?, channel_name_version = ?"
                        + " WHERE video_id = ? AND channel_name_version < ?");
    }

    @Test
    void aDeleteSetsOnlyTheStatusAndTheVersion() {
        assertThat(CopySql.markDeleted(USER_COPY, USER_COPY.group("user"), "status")).isEqualTo(
                "INSERT INTO user_copy (user_id, status, version) VALUES (?, 'DELETED', ?)"
                        + " ON CONFLICT (user_id) DO UPDATE SET status = EXCLUDED.status, version = EXCLUDED.version"
                        + " WHERE user_copy.version < EXCLUDED.version");
    }
}
