package com.equipops.inventory;

import java.util.function.Supplier;

import com.equipops.inventory.InventoryRepository.ReservationRecord;

/**
 * Per-logical-command holder for the unlocked reservation snapshot used by
 * issue/return/release. The caller fixes the first snapshot after static
 * request validation and before the possibly blocking idempotency claim; the
 * locked path and whole-transaction retries after MySQL 1213/1205 lock
 * failures reuse that same snapshot. It is scoped to one request and never
 * shared across commands.
 */
public final class ReservationSnapshotHolder {

    private ReservationRecord snapshot;
    private boolean captured;

    public void capture(ReservationRecord snapshot) {
        java.util.Objects.requireNonNull(snapshot, "snapshot");
        if (!captured) {
            this.snapshot = snapshot;
            this.captured = true;
        }
    }

    public ReservationRecord getOrCapture(Supplier<ReservationRecord> loader) {
        if (!captured) {
            capture(loader.get());
        }
        return snapshot;
    }
}
