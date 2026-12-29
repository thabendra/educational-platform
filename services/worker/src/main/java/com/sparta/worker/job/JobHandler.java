package com.sparta.worker.job;

import java.io.IOException;

import com.sparta.contracts.events.ProcessVideo;

/**
 * The work on one job, while {@link JobPoller} keeps its message hidden (WRK-01). The poller decides what happens to
 * the message by how this returns:
 * <ul>
 *   <li>it returns: the job is over (its result sent, WRK-06, or nothing to do because the raw file is gone): the
 *       message is deleted;</li>
 *   <li>it throws: the try failed: the message's visibility is set to 0 and it comes back at once (WRK-06's retry
 *       rule, BR-PR-05);</li>
 *   <li>it is interrupted (the pod stops): the same, so another pod starts the job again from the beginning.</li>
 * </ul>
 */
@FunctionalInterface
public interface JobHandler {

    /**
     * One received job.
     *
     * @param message      the message, its keys checked ({@link JobMessage})
     * @param receiveCount SQS's ApproximateReceiveCount: 1 the first time
     * @param messageId    SQS's id of the message, for the logs
     */
    record Job(ProcessVideo message, int receiveCount, String messageId) {
    }

    void handle(Job job) throws IOException, InterruptedException;
}
