package com.sparta.platform.jobs;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.random.RandomGenerator;

import org.springframework.scheduling.support.CronExpression;
import org.springframework.scheduling.support.CronTrigger;

/**
 * The timing rules of scheduled jobs (PLT-07, §6.3):
 * <ul>
 *   <li>every cron is read in UTC, never in the pod's time zone;</li>
 *   <li>each start waits a random 0 to min(start-jitter-max, one tenth of the job's period);</li>
 *   <li>jobs that run every minute or more often get no wait.</li>
 * </ul>
 */
final class JobTiming {

    private static final Duration NO_JITTER_UP_TO = Duration.ofMinutes(1);

    private JobTiming() {
    }

    /** The trigger of a job: its cron read in UTC, whatever the pod's time zone is. */
    static CronTrigger trigger(String cron) {
        return new CronTrigger(cron, ZoneOffset.UTC);
    }

    /** The time between the next two runs after {@code from}, in UTC. */
    static Duration period(CronExpression cron, ZonedDateTime from) {
        ZonedDateTime first = cron.next(from.withZoneSameInstant(ZoneOffset.UTC));
        ZonedDateTime second = first == null ? null : cron.next(first);
        if (second == null) {
            throw new IllegalArgumentException("cron never runs twice: " + cron);
        }
        return Duration.between(first, second);
    }

    /** The longest random wait for a job with this period. */
    static Duration maxJitter(Duration period, Duration jitterMax) {
        if (period.compareTo(NO_JITTER_UP_TO) <= 0) {
            return Duration.ZERO;
        }
        Duration tenth = period.dividedBy(10);
        return tenth.compareTo(jitterMax) < 0 ? tenth : jitterMax;
    }

    /** A random wait from 0 to {@code max}, in whole milliseconds. */
    static Duration pick(Duration max, RandomGenerator random) {
        long maxMillis = max.toMillis();
        return maxMillis <= 0 ? Duration.ZERO : Duration.ofMillis(random.nextLong(maxMillis + 1));
    }
}
