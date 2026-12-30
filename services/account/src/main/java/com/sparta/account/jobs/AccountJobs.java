package com.sparta.account.jobs;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.sparta.platform.jobs.PurgeJob;
import com.sparta.platform.jobs.PurgeRegistration;

/**
 * Account's retention purges (ACC-23, NFR-PR-02, §8.12; decision D112 a). The platform (PLT-07) runs each one daily
 * at shared.purge.daily-cron plus jitter, on one pod, in batches of shared.purge.batch-size (the oldest rows first,
 * through the time column's index); safe to run late or twice. They are listed at GET /actuator/jobs on the
 * management port, and POST /actuator/jobs/&lt;name&gt;/run starts one now. Rows deleted: job_rows_deleted_total{job}.
 *
 * <p>Not purged here: users (a removed account stays as a tombstone, CR-10); the outbox and idempotency records
 * (their libraries register those); sessions, codes, lockouts and pending sign-ups (Redis expires them). A retention
 * of 0 days or less stops start-up (PurgeRegistration). The settings are read as they are (decision D114 a).
 */
@Configuration(proxyBeanMethods = false)
class AccountJobs {

    static final String ACTION_LOG = "account.purge-action-log";
    static final String FEEDBACK = "account.purge-feedback";
    static final String INVITES = "account.purge-invites";

    /** The Super Admin's action log, 1 year (index: V9 action_log_created_idx); a removed vendor's rows too. */
    @Bean
    PurgeRegistration accountPurgeActionLog(@Value("${sparta.account.retention.action-log-days}") int days) {
        return PurgeJob.register(ACTION_LOG, "action_log", "created_at", Duration.ofDays(days), "");
    }

    /** Feedback, NEW or REVIEWED, 1 year after it was sent (index: V13 feedback_created_idx, decision D113 a). */
    @Bean
    PurgeRegistration accountPurgeFeedback(@Value("${sparta.account.retention.feedback-days}") int days) {
        return PurgeJob.register(FEEDBACK, "feedback", "created_at", Duration.ofDays(days), "");
    }

    /**
     * Used or expired invite links, 30 days after their last change (index: V7 vendor_invites_updated_idx, whose
     * WHERE is this condition). A SENT link is never purged: it ends as EXPIRED (at the accept, or the next resend)
     * and goes 30 days later.
     */
    @Bean
    PurgeRegistration accountPurgeInvites(@Value("${sparta.account.retention.invite-links-days}") int days) {
        return PurgeJob.register(INVITES, "vendor_invites", "updated_at", Duration.ofDays(days), "status <> 'SENT'");
    }
}
