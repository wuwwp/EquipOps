package com.equipops.workorder;

/**
 * Raised when the database unique index on active_dedup_key rejects a new
 * work order because another open work order already owns the key.
 */
public class DuplicateDedupKeyException extends RuntimeException {

    public DuplicateDedupKeyException(Throwable cause) {
        super("Active dedup key already exists", cause);
    }
}
