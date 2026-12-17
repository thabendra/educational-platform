package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The purge SQL built from a registration, and the checks on its names (PLT-07 unit tests). */
class PurgeJobTest {

    private static final Duration DAYS_90 = Duration.ofDays(90);

    @Test
    void buildsOneBatchDeleteOfTheOldestRowsThroughTheTimeColumn() {
        PurgeRegistration purge = PurgeJob.register("notification.purge-notices", "notices", "created_at", DAYS_90, "");

        assertThat(PurgeJob.deleteBatchSql(purge)).isEqualTo(
                "DELETE FROM notices WHERE ctid IN (SELECT ctid FROM notices"
                        + " WHERE created_at < now() - make_interval(secs => ?)"
                        + " ORDER BY created_at LIMIT ?)");
    }

    @Test
    void putsTheExtraConditionInBracketsSoAnOrCannotWidenTheDelete() {
        PurgeRegistration purge = PurgeJob.register("account.purge-outbox", "outbox", "published_at", DAYS_90,
                "  published_at IS NOT NULL OR false ");

        assertThat(PurgeJob.deleteBatchSql(purge)).isEqualTo(
                "DELETE FROM outbox WHERE ctid IN (SELECT ctid FROM outbox"
                        + " WHERE published_at < now() - make_interval(secs => ?)"
                        + " AND (published_at IS NOT NULL OR false)"
                        + " ORDER BY published_at LIMIT ?)");
    }

    @Test
    void aMissingExtraConditionMeansNone() {
        PurgeRegistration purge = PurgeJob.register("chat.purge-things", "things", "created_at", DAYS_90, null);

        assertThat(purge.extraCondition()).isEmpty();
        assertThat(PurgeJob.deleteBatchSql(purge)).doesNotContain("AND");
    }

    @ParameterizedTest
    @ValueSource(strings = {"notices; DROP TABLE users", "Notices", "public.notices", "no tices", "1notices", ""})
    void refusesATableNameThatIsNotAPlainLowercaseName(String table) {
        assertThatThrownBy(() -> PurgeJob.register("notification.purge-notices", table, "created_at", DAYS_90, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("table");
    }

    @ParameterizedTest
    @ValueSource(strings = {"created_at DESC", "createdAt", "created_at--", "now()"})
    void refusesATimeColumnThatIsNotAPlainLowercaseName(String column) {
        assertThatThrownBy(() -> PurgeJob.register("notification.purge-notices", "notices", column, DAYS_90, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("timeColumn");
    }

    @ParameterizedTest
    @ValueSource(strings = {"purge", "Notification.purge", "notification.purge_notices", "notification.Purge"})
    void refusesAJobNameThatJobLockWouldRefuse(String name) {
        assertThatThrownBy(() -> PurgeJob.register(name, "notices", "created_at", DAYS_90, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("job name");
    }

    @Test
    void refusesAJobNameLongerThanTheColumn() {
        String name = "notification." + "a".repeat(80);
        assertThatThrownBy(() -> PurgeJob.register(name, "notices", "created_at", DAYS_90, ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesAnExtraConditionWithASecondStatement() {
        assertThatThrownBy(() -> PurgeJob.register("notification.purge-notices", "notices", "created_at", DAYS_90,
                "true; DELETE FROM users")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(";");
    }

    @Test
    void refusesAZeroOrNegativeRetention() {
        assertThatThrownBy(() -> PurgeJob.register("notification.purge-notices", "notices", "created_at",
                Duration.ZERO, "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PurgeJob.register("notification.purge-notices", "notices", "created_at",
                Duration.ofDays(-1), "")).isInstanceOf(IllegalArgumentException.class);
    }
}
