package com.equipops.permit;

import java.util.Map;

import org.springframework.http.HttpStatus;

import com.equipops.shared.web.ApiException;

/**
 * Permit gate rejection carrying the expected/latest version and current
 * permit result so callers can audit the failed attempt without changing the
 * original error response.
 */
public class PermitGateException extends ApiException {

    private final int expectedPermitVersion;
    private final int latestPermitVersion;
    private final String permitResult;

    public PermitGateException(String code, String message, int expectedPermitVersion,
                               int latestPermitVersion, String permitResult) {
        super(HttpStatus.CONFLICT, code, message, Map.of(), null);
        this.expectedPermitVersion = expectedPermitVersion;
        this.latestPermitVersion = latestPermitVersion;
        this.permitResult = permitResult;
    }

    public int expectedPermitVersion() {
        return expectedPermitVersion;
    }

    public int latestPermitVersion() {
        return latestPermitVersion;
    }

    public String permitResult() {
        return permitResult;
    }
}
