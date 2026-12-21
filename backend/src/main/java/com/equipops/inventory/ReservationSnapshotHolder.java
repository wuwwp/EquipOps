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

    private enum State {
        NOT_CAPTURED,
        MISSING,
        PRESENT
    }

    private ReservationRecord snapshot;
    private State state = State.NOT_CAPTURED;

    public void capture(ReservationRecord snapshot) {
        java.util.Objects.requireNonNull(snapshot, "snapshot");
        if (state == State.NOT_CAPTURED) {
            this.snapshot = snapshot;
            this.state = State.PRESENT;
        }
    }

    public void captureMissing() {
        if (state == State.NOT_CAPTURED) {
            this.snapshot = null;
            this.state = State.MISSING;
        }
    }

    public boolean isCaptured() {
        return state != State.NOT_CAPTURED;
    }

    public boolean isMissing() {
        return state == State.MISSING;
    }

    public ReservationRecord snapshot() {
        if (state != State.PRESENT) {
            throw new IllegalStateException("Reservation snapshot is not present");
        }
        return snapshot;
    }

    public ReservationRecord getOrCapture(Supplier<ReservationRecord> loader) {
        if (state == State.NOT_CAPTURED) {
            ReservationRecord loaded = loader.get();
            if (loaded == null) {
                captureMissing();
            } else {
                capture(loaded);
            }
        }
        return state == State.PRESENT ? snapshot : null;
    }
}
