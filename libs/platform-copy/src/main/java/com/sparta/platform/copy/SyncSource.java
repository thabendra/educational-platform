package com.sparta.platform.copy;

/**
 * Where the resync job reads a copy's rows from: the owner's sync call (PLT-06 sync_paging_rules), wrapped by the
 * feature spec that owns the copy, so this library knows no proto. For example ENG-01 wraps
 * AccountSyncService/ListAccountsForSync and maps each AccountSyncItem to a user_copy row.
 *
 * <p>The owner returns rows in primary-key order ({@code WHERE id > after_id ORDER BY id LIMIT page_size}); the call
 * goes through the client policy of client-policies.yaml (timeout, retries) and throws when the owner can't answer.
 */
@FunctionalInterface
public interface SyncSource {

    /**
     * One page of the owner's rows.
     *
     * @param afterId  empty for the first page, then the previous page's {@link SyncPage#nextAfterId()}
     * @param pageSize how many owner rows at most (shared.copy.resync-page-size)
     */
    SyncPage page(String afterId, int pageSize);
}
