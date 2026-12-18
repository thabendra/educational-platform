package com.sparta.platform.listener;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Work outside the database (an SSE push, a Redis publish, an email) that runs only after the current transaction
 * committed (PLT-05, §8.3):
 *
 * <pre>{@code
 * Notice notice = notices.save(...);                         // in the handler's transaction
 * AfterCommit.run(() -> sse.push(notice.userId(), notice));  // only if that transaction commits
 * }</pre>
 *
 * <ul>
 *   <li>On a rollback (the handler threw, the commit failed) the work never runs.</li>
 *   <li>It runs right after the commit, on the same thread, in the order registered, before the message is
 *       deleted.</li>
 *   <li>It must be safe to miss or repeat: a pod can die just after the commit. When it throws, the failure is logged
 *       (WARN {@code listener.after_commit_failed}), the other work still runs and the event stays handled: the
 *       database part is already committed.</li>
 * </ul>
 */
public final class AfterCommit {

    private static final Logger log = LoggerFactory.getLogger(AfterCommit.class);

    private AfterCommit() {
    }

    /** Runs {@code work} after the current transaction commits; refused outside a transaction. */
    public static void run(Runnable work) {
        if (work == null) {
            throw new IllegalArgumentException("work is required");
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "AfterCommit.run needs a transaction: call it from a handler (or other @Transactional code)");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    work.run();
                } catch (RuntimeException e) {
                    log.atWarn().addKeyValue("event", "listener.after_commit_failed")
                            .addKeyValue("error", MessageHandling.error(e)).log("listener.after_commit_failed");
                }
            }
        });
    }
}
