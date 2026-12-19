package com.equipops.shared.idempotency;

public record IdempotencyClaimResult(Status status, IdempotencyRecord record) {

    public enum Status {
        OWNED,
        REPLAY,
        CONFLICT,
        IN_PROGRESS
    }

    public static IdempotencyClaimResult owned(IdempotencyRecord record) {
        return new IdempotencyClaimResult(Status.OWNED, record);
    }

    public static IdempotencyClaimResult replay(IdempotencyRecord record) {
        return new IdempotencyClaimResult(Status.REPLAY, record);
    }

    public static IdempotencyClaimResult conflict() {
        return new IdempotencyClaimResult(Status.CONFLICT, null);
    }

    public static IdempotencyClaimResult inProgress() {
        return new IdempotencyClaimResult(Status.IN_PROGRESS, null);
    }
}
