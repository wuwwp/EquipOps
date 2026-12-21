package com.equipops.inventory;

import java.util.function.Supplier;

import com.equipops.inventory.InventoryRepository.ReservationRecord;

/**
 * Per-logical-command holder for the unlocked reservation snapshot used by
 * issue/return/release. The first snapshot is captured on the first attempt and
 * reused across whole-transaction retries after MySQL 1213/1205 lock failures;
 * it is scoped to one request and never shared across commands.
 */
public final class ReservationSnapshotHolder {

    private ReservationRecord snapshot;
    private boolean captured;

    public ReservationRecord getOrCapture(Supplier<ReservationRecord> loader) {
        if (!captured) {
            snapshot = loader.get();
            captured = true;
        }
        return snapshot;
    }
}
