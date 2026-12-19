package com.equipops.identity;

import com.equipops.shared.security.JwtTokenService.IssuedToken;

public record LoginOutcome(Status status, IssuedToken token, UserAccount user, long retryAfterSeconds) {

    public enum Status {
        SUCCESS,
        INVALID_CREDENTIALS,
        ACCOUNT_LOCKED
    }

    public static LoginOutcome success(IssuedToken token, UserAccount user) {
        return new LoginOutcome(Status.SUCCESS, token, user, 0);
    }

    public static LoginOutcome invalidCredentials() {
        return new LoginOutcome(Status.INVALID_CREDENTIALS, null, null, 0);
    }

    public static LoginOutcome accountLocked(long retryAfterSeconds) {
        return new LoginOutcome(Status.ACCOUNT_LOCKED, null, null, retryAfterSeconds);
    }
}
