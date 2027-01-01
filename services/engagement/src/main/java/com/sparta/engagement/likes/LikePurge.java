package com.sparta.engagement.likes;

import java.time.Duration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.PurgeJob;
import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.platform.jobs.PurgeRunner;
import com.sparta.platform.jobs.SpartaJob;

/**
 * The job engagement.purge-unliked (ENG-09, §8.12): every engagement.likes.unliked-purge-interval-min (60) minutes,
 * on one pod (its lease, PLT-07), deletes the likes unliked longer ago than the Undo window (engagement.likes.undo-sec,
 * 10 s): after it a like is a fresh one anyway, so the row only takes space. Current likes and recent unlikes stay.
 *
 * <p>Batches of shared.purge.batch-size, oldest first on likes_unliked_idx, by the platform's {@link PurgeRunner}
 * (D237 a). The registration is not a bean: a PurgeRegistration bean would also run at the daily purge time.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class LikePurge {

    static final String NAME = "engagement.purge-unliked";

    private final PurgeRunner runner;
    private final PurgeRegistration purge;

    public LikePurge(PurgeRunner runner, LikeSettings settings) {
        this.runner = runner;
        this.purge = registration(settings);
    }

    /** The purge: likes whose unliked_at is older than the Undo window. */
    static PurgeRegistration registration(LikeSettings settings) {
        return PurgeJob.register(NAME, "likes", "unliked_at", Duration.ofSeconds(settings.undoSec()),
                "unliked_at IS NOT NULL");
    }

    @SpartaJob(name = NAME, cron = "0 0/${sparta.engagement.likes.unliked-purge-interval-min} * * * *")
    public void run(JobContext context) {
        runner.run(purge, context);
    }
}
