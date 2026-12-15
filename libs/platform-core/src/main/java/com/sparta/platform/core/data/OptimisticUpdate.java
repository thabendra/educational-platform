package com.sparta.platform.core.data;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The version check for native SQL updates (PLT-03 main flow 5). Such a statement sets
 * {@code version = version + 1} and, when it checks, adds {@code AND version = :expected}; then:
 *
 * <pre>{@code
 * OptimisticUpdate.requireOneRow(jdbc.update(
 *     "UPDATE videos SET title = ?, version = version + 1 WHERE id = ? AND version = ?", title, id, expected));
 * }</pre>
 */
public final class OptimisticUpdate {

    private OptimisticUpdate() {
    }

    /**
     * 1 row: done. 0 rows: someone saved first (or the row is gone), so EDIT_CONFLICT and the transaction
     * rolls back. More than 1: the WHERE clause does not name one row, which is a bug.
     */
    public static void requireOneRow(int count) {
        if (count == 0) {
            throw new SpartaException(ErrorCode.EDIT_CONFLICT);
        }
        if (count != 1) {
            throw new IllegalStateException("Expected 1 row, but " + count + " changed: the WHERE clause must name one row by id");
        }
    }
}
