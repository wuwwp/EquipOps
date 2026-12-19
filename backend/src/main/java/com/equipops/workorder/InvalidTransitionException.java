package com.equipops.workorder;

import java.util.Map;

import org.springframework.http.HttpStatus;

import com.equipops.shared.web.ApiException;

/**
 * Rejected work-order status transition; carries the details needed to write
 * the independent work_order.transition_rejected audit row after rollback.
 */
public class InvalidTransitionException extends ApiException {

    private final long workOrderId;
    private final String currentStatus;
    private final String attemptedAction;
    private final String expectedFrom;

    public InvalidTransitionException(long workOrderId, String currentStatus,
                                      String attemptedAction, String expectedFrom, String message) {
        super(HttpStatus.CONFLICT, "INVALID_TRANSITION", message, Map.of(), null);
        this.workOrderId = workOrderId;
        this.currentStatus = currentStatus;
        this.attemptedAction = attemptedAction;
        this.expectedFrom = expectedFrom;
    }

    public long workOrderId() {
        return workOrderId;
    }

    public String currentStatus() {
        return currentStatus;
    }

    public String attemptedAction() {
        return attemptedAction;
    }

    public String expectedFrom() {
        return expectedFrom;
    }
}
