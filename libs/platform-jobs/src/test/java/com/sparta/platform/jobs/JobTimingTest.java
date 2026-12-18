package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Random;
import java.util.TimeZone;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.scheduling.support.SimpleTriggerContext;

/** Cron and start-offset calculation (PLT-07 unit tests, §6.3). */
class JobTimingTest {

    private static final ZonedDateTime NOW = ZonedDateTime.parse("2026-12-17T10:15:30Z");
    private static final Duration JITTER_MAX = Duration.ofSeconds(300);

    private static Duration period(String cron) {
        return JobTiming.period(CronExpression.parse(cron), NOW);
    }

    @Test
    void thePeriodIsTheTimeBetweenTwoRuns() {
        assertThat(period("0 0 2 * * *")).isEqualTo(Duration.ofDays(1));
        assertThat(period("0 0 * * * *")).isEqualTo(Duration.ofHours(1));
        assertThat(period("0 */20 * * * *")).isEqualTo(Duration.ofMinutes(20));
        assertThat(period("*/5 * * * * *")).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void theLongestWaitIsTheSmallerOfTheSettingAndATenthOfThePeriod() {
        assertThat(JobTiming.maxJitter(Duration.ofDays(1), JITTER_MAX)).isEqualTo(Duration.ofSeconds(300));
        assertThat(JobTiming.maxJitter(Duration.ofHours(1), JITTER_MAX)).isEqualTo(Duration.ofSeconds(300));
        assertThat(JobTiming.maxJitter(Duration.ofMinutes(20), JITTER_MAX)).isEqualTo(Duration.ofSeconds(120));
        assertThat(JobTiming.maxJitter(Duration.ofMinutes(10), JITTER_MAX)).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void jobsEveryMinuteOrMoreOftenGetNoWait() {
        assertThat(JobTiming.maxJitter(Duration.ofMinutes(1), JITTER_MAX)).isZero();
        assertThat(JobTiming.maxJitter(Duration.ofSeconds(5), JITTER_MAX)).isZero();     // the counts job, ENG-11
    }

    @Test
    void aZeroSettingTurnsTheWaitOff() {
        assertThat(JobTiming.maxJitter(Duration.ofDays(1), Duration.ZERO)).isZero();
    }

    @Test
    void theRandomWaitStaysBetweenZeroAndTheLongest() {
        Random random = new Random(7);
        Duration max = Duration.ofSeconds(300);
        long below = 0;
        for (int i = 0; i < 2_000; i++) {
            Duration wait = JobTiming.pick(max, random);
            assertThat(wait).isBetween(Duration.ZERO, max);
            if (wait.compareTo(Duration.ofSeconds(150)) < 0) {
                below++;
            }
        }
        assertThat(below).as("spread over the whole range").isBetween(800L, 1_200L);
        assertThat(JobTiming.pick(Duration.ZERO, random)).isZero();
    }

    @Test
    void theCronIsReadInUtcWhateverThePodsTimeZone() {
        TimeZone before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Colombo"));       // UTC+05:30
            // A fixed "now": without a last completion, CronTrigger counts from the context's clock.
            var context = new SimpleTriggerContext(Clock.fixed(Instant.parse("2026-12-17T10:00:00Z"), ZoneOffset.UTC));

            Instant next = JobTiming.trigger("0 0 2 * * *").nextExecution(context);

            assertThat(next).isEqualTo(Instant.parse("2026-12-18T02:00:00Z"));
        } finally {
            TimeZone.setDefault(before);
        }
    }

    @Test
    void thePeriodDoesNotDependOnTheZoneOfTheStartTime() {
        ZonedDateTime colombo = NOW.withZoneSameInstant(ZoneId.of("Asia/Colombo"));
        assertThat(JobTiming.period(CronExpression.parse("0 0 2 * * *"), colombo)).isEqualTo(Duration.ofDays(1));
    }

    @Test
    void aCronThatNeverRunsTwiceIsRefused() {
        assertThatThrownBy(() -> period("0 0 0 30 2 *"))                  // 30 February
                .isInstanceOf(IllegalArgumentException.class);
    }
}
