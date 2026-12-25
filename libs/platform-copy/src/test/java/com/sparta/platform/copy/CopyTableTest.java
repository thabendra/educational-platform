package com.sparta.platform.copy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CopyTableTest {

    // ── The copies of SPARTA (PLT-06 database.copies_in_sparta) ─────────────────────────────────────────────────

    @Test
    void userCopyHasOneGroupAndAStatus() {
        CopyTable userCopy = CopyTable.builder("user_copy").key("user_id")
                .group("user", "version", "username", "first_name", "last_name", "role", "status")
                .statusColumn("status")
                .build();

        assertThat(userCopy.name()).isEqualTo("user_copy");
        assertThat(userCopy.key()).isEqualTo("user_id");
        assertThat(userCopy.statusColumn()).contains("status");
        CopyGroup user = userCopy.group("user");
        assertThat(user.versionColumn()).isEqualTo("version");
        assertThat(user.columns()).containsExactly("username", "first_name", "last_name", "role", "status");
        assertThat(user.byRowKey()).isTrue();
    }

    @Test
    void vendorCopyHasTwoGroupsFromTwoSourcesEachWithItsOwnVersion() {
        CopyTable vendorCopy = CopyTable.builder("vendor_copy").key("vendor_id")
                .group("name", "name_version", "channel_name", "status", "rights_accepted")
                .group("subscribers", "subs_version", "subscribers")
                .statusColumn("status")
                .build();

        assertThat(vendorCopy.groups()).extracting(CopyGroup::name).containsExactly("name", "subscribers");
        assertThat(vendorCopy.group("subscribers").versionColumn()).isEqualTo("subs_version");
        assertThat(vendorCopy.groups()).allMatch(CopyGroup::byRowKey);
    }

    @Test
    void videoCopysChannelGroupIsKeyedByTheVendor() {
        CopyTable videoCopy = CopyTable.builder("video_copy").key("video_id")
                .group("video", "version", "vendor_id", "status", "title")
                .groupBy("channel", "channel_name_version", "vendor_id", "channel_name")
                .statusColumn("status")
                .build();

        CopyGroup channel = videoCopy.group("channel");
        assertThat(channel.keyedBy()).contains("vendor_id");
        assertThat(channel.byRowKey()).isFalse();
        assertThat(videoCopy.group("video").byRowKey()).isTrue();
    }

    @Test
    void aCopyWithoutStatusHasNone() {
        CopyTable copy = CopyTable.builder("test_copy").key("id").group("name", "name_version", "name").build();

        assertThat(copy.statusColumn()).isEmpty();
    }

    @Test
    void anUnknownGroupIsNamedWithTheOnesThatExist() {
        CopyTable copy = CopyTable.builder("test_copy").key("id").group("name", "name_version", "name").build();

        assertThatThrownBy(() -> copy.group("score"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("test_copy has no group 'score'").hasMessageContaining("[name]");
    }

    @Test
    void theDeclarationCannotBeChangedAfterwards() {
        CopyTable copy = CopyTable.builder("test_copy").key("id").group("name", "name_version", "name").build();

        assertThatThrownBy(() -> copy.groups().add(new CopyGroup("x", "x_version", List.of("x"), Optional.empty())))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> copy.group("name").columns().add("other"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    // ── What build() refuses ──────────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"User_copy", "user-copy", "user copy", "user_copy; drop table x", "1copy", "\"user_copy\"", ""})
    void aTableNameThatIsNotPlainSnakeCaseIsRefused(String table) {
        assertRefused(CopyTable.builder(table).key("id").group("name", "name_version", "name"),
                "table name '" + table + "' is not a plain snake_case identifier");
    }

    @Test
    void aColumnThatIsNotPlainSnakeCaseIsRefused() {
        assertRefused(CopyTable.builder("test_copy").key("id").group("name", "name_version", "name, secret"),
                "column of group 'name' 'name, secret' is not a plain snake_case identifier");
    }

    @Test
    void aTooLongIdentifierIsRefused() {
        String column = "c".repeat(64);   // PostgreSQL keeps 63 bytes and would cut it silently
        assertRefused(CopyTable.builder("test_copy").key("id").group("name", "name_version", column),
                "is not a plain snake_case identifier");
    }

    @Test
    void aTableWithoutKeyIsRefused() {
        assertRefused(CopyTable.builder("test_copy").group("name", "name_version", "name"), "has no key column");
    }

    @Test
    void aTableWithoutGroupIsRefused() {
        assertRefused(CopyTable.builder("test_copy").key("id"), "has no field group");
    }

    @Test
    void aGroupWithoutColumnIsRefused() {
        assertRefused(CopyTable.builder("test_copy").key("id").group("name", "name_version"), "group 'name' has no column");
    }

    @Test
    void aGroupDeclaredTwiceIsRefused() {
        assertRefused(CopyTable.builder("test_copy").key("id")
                .group("name", "name_version", "name").group("name", "other_version", "other"),
                "declares the group 'name' twice");
    }

    @Test
    void aColumnInTwoGroupsIsRefused() {
        assertRefused(CopyTable.builder("test_copy").key("id")
                .group("name", "name_version", "name", "status").group("score", "score_version", "score", "status"),
                "uses 'status' twice");
    }

    @Test
    void twoGroupsSharingAVersionColumnAreRefused() {
        assertRefused(CopyTable.builder("test_copy").key("id")
                .group("name", "version", "name").group("score", "version", "score"),
                "uses 'version' twice");
    }

    @Test
    void theKeyInsideAGroupIsRefused() {
        assertRefused(CopyTable.builder("test_copy").key("id").group("name", "name_version", "id", "name"),
                "uses 'id' twice");
    }

    @Test
    void updatedAtIsRefusedBecauseTheTriggerSetsIt() {
        assertRefused(CopyTable.builder("test_copy").key("id").group("name", "name_version", "name", "updated_at"),
                "declares updated_at, which the copy trigger sets");
    }

    @ParameterizedTest
    @ValueSource(strings = {"email", "contact_email", "email_verified"})
    void anEmailColumnIsRefused(String column) {
        assertRefused(CopyTable.builder("user_copy").key("user_id").group("user", "version", "username", column),
                "never email (NFR-PR-01)");
    }

    @Test
    void aStatusColumnOutsideTheGroupsIsRefused() {
        assertRefused(CopyTable.builder("test_copy").key("id").group("name", "name_version", "name").statusColumn("status"),
                "status column 'status' is not a column of a group found by the key");
    }

    @Test
    void aStatusColumnInAGroupKeyedByAnotherColumnIsRefused() {
        assertRefused(CopyTable.builder("video_copy").key("video_id")
                .group("video", "version", "vendor_id", "title")
                .groupBy("channel", "channel_name_version", "vendor_id", "channel_name", "status")
                .statusColumn("status"),
                "status column 'status' is not a column of a group found by the key");
    }

    @Test
    void aTableWithOnlyGroupsKeyedByAnotherColumnIsRefused() {
        assertRefused(CopyTable.builder("video_copy").key("video_id")
                .groupBy("channel", "channel_name_version", "vendor_id", "channel_name"),
                "no event could ever create a row");
    }

    @Test
    void aGroupKeyedByAColumnNoGroupHasIsRefused() {
        assertRefused(CopyTable.builder("video_copy").key("video_id")
                .group("video", "version", "title")
                .groupBy("channel", "channel_name_version", "vendor_id", "channel_name"),
                "group 'channel' is keyed by 'vendor_id', which is not a column of a group found by the key");
    }

    @Test
    void aGroupKeyedByTheTablesKeyIsRefused() {
        assertRefused(CopyTable.builder("video_copy").key("video_id")
                .group("video", "version", "title")
                .groupBy("channel", "channel_name_version", "video_id", "channel_name"),
                "keyed by 'video_id', which is not a column of a group found by the key");
    }

    private static void assertRefused(CopyTable.Builder builder, String message) {
        assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }
}
