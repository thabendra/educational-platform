package com.sparta.video.delete;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The delete job's settings (VID-16), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param delete tries before DELETE_FAILED (video.delete.max-attempts, 3, at most 3: delete_jobs_attempts_ck), the
 *               job's interval (video.delete.job-interval-sec, 10) and the wait before try 2 and 3
 *               (video.delete.retry-backoff-sec, [60, 300])
 */
@ConfigurationProperties("sparta.video")
public record DeleteSettings(Delete delete) {

    /** delete_jobs_attempts_ck allows 0 to 3. */
    static final int MAX_ATTEMPTS = 3;
    static final int MINUTE_SEC = 60;

    public DeleteSettings {
        if (delete == null) {
            throw new IllegalArgumentException("sparta.video.delete must be set");
        }
    }

    public record Delete(Integer maxAttempts, Integer jobIntervalSec, List<Integer> retryBackoffSec) {
        public Delete {
            if (maxAttempts == null || maxAttempts < 1 || maxAttempts > MAX_ATTEMPTS) {
                throw new IllegalArgumentException("sparta.video.delete.max-attempts must be 1 to " + MAX_ATTEMPTS);
            }
            if (jobIntervalSec == null || jobIntervalSec < 1 || MINUTE_SEC % jobIntervalSec != 0) {
                // The jobs library runs by cron (PLT-07): only an interval that divides a minute is a fixed rate.
                throw new IllegalArgumentException("sparta.video.delete.job-interval-sec must divide 60 (1, 2, 3, 4,"
                        + " 5, 6, 10, 12, 15, 20, 30 or 60), not " + jobIntervalSec);
            }
            if (retryBackoffSec == null || retryBackoffSec.size() < maxAttempts - 1
                    || retryBackoffSec.stream().anyMatch(s -> s == null || s < 1)) {
                throw new IllegalArgumentException("sparta.video.delete.retry-backoff-sec needs a positive wait before"
                        + " each try after the first (" + (maxAttempts - 1) + ")");
            }
            retryBackoffSec = List.copyOf(retryBackoffSec);
        }

        /** The job's cron: 10 → at :00, :10, … each minute; 60 → each minute at :00. */
        public String jobCron() {
            return jobIntervalSec == MINUTE_SEC ? "0 * * * * *" : "*/" + jobIntervalSec + " * * * * *";
        }

        /** The wait after failed try {@code attempt} (1 = the first). */
        public int backoffAfter(int attempt) {
            return retryBackoffSec.get(Math.min(attempt, retryBackoffSec.size()) - 1);
        }
    }
}
