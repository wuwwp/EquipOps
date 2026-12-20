package com.equipops.repair;

import org.springframework.http.HttpStatus;

import com.equipops.permit.PermitGateException;
import com.equipops.shared.web.ApiException;

/**
 * Start rejected by the permit gate; preserves the original 409 code/message
 * and carries details for the independent work_order.start_rejected audit row.
 */
public class StartRejectedException extends ApiException {

    private final long workOrderId;
    private final String currentStatus;
    private final int expectedPermitVersion;
    private final int latestPermitVersion;
    private final String permitResult;

    public StartRejectedException(long workOrderId, String currentStatus, PermitGateException cause) {
        super(HttpStatus.CONFLICT, cause.code(), cause.getMessage(), cause.details(), null);
        this.workOrderId = workOrderId;
        this.currentStatus = currentStatus;
        this.expectedPermitVersion = cause.expectedPermitVersion();
        this.latestPermitVersion = cause.latestPermitVersion();
        this.permitResult = cause.permitResult();
    }

    public long workOrderId() {
        return workOrderId;
    }

    public String currentStatus() {
        return currentStatus;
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
