package com.equipops.identity;

public record LoginOutcome(Status status, String sessionId, UserAccount user, long retryAfterSeconds) {

    public enum Status {
        SUCCESS,
        INVALID_CREDENTIALS,
        ACCOUNT_LOCKED
    }

    public static LoginOutcome success(String sessionId, UserAccount user) {
        return new LoginOutcome(Status.SUCCESS, sessionId, user, 0);
    }

    public static LoginOutcome invalidCredentials() {
        return new LoginOutcome(Status.INVALID_CREDENTIALS, null, null, 0);
    }

    public static LoginOutcome accountLocked(long retryAfterSeconds) {
        return new LoginOutcome(Status.ACCOUNT_LOCKED, null, null, retryAfterSeconds);
    }
}