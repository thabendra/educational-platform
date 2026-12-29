package com.sparta.worker.job;

import com.sparta.contracts.events.ProcessVideo;

/**
 * Sends a job's result to Video on sparta-results (WRK-06, D79). The message is deleted only after this returns, so a
 * result is never lost (NFR-RE-07); a failure throws and the job comes back.
 */
public interface ResultReporter {

    /** DONE, with what the done marker's meta.json says (durations, renditions). */
    void done(ProcessVideo job, String metaJson);

    /** FAILED: every try was used (receive count above worker.max-attempts, FR-PR-06). */
    void failed(ProcessVideo job);
}
