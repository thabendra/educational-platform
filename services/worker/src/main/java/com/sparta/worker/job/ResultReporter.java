package com.sparta.worker.job;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Reason;

/**
 * Sends a job's result to Video on sparta-results (WRK-06, D79). The message is deleted only after this returns, so a
 * result is never lost (NFR-RE-07). When SQS does not accept the result it throws {@link Unsent}: the job's message
 * then stays hidden and comes back after the visibility timeout ({@link JobHandler.LeaveHidden}). Any other failure
 * (an unreadable meta.json) is an error like any other.
 */
public interface ResultReporter {

    /** SQS did not accept the result (unreachable, refused, no answer in time). */
    final class Unsent extends RuntimeException {

        public Unsent(Throwable cause) {
            super("the result was not accepted by sparta-results (" + cause.getClass().getSimpleName() + ")", cause);
        }
    }

    /** DONE, with what the done marker's meta.json says (durations, renditions). */
    void done(ProcessVideo job, String metaJson);

    /** REJECTED: the file can't be published, for this reason (WRK-02, WRK-04); Video tells the vendor (VID-07). */
    void rejected(ProcessVideo job, Reason reason);

    /** FAILED: every try was used (receive count above worker.max-attempts, FR-PR-06). */
    void failed(ProcessVideo job);
}
