package com.equipops.workorder.web;

import java.time.Instant;

import com.equipops.repair.RepairRepository.AcceptanceRecordRecord;

public record AcceptanceRecordResponse(
        long id,
        long work_order_id,
        long repair_cycle_id,
        String result,
        String comment,
        String rework_reason,
        long accepted_by,
        Instant accepted_at,
        Instant created_at) {

    public static AcceptanceRecordResponse from(AcceptanceRecordRecord record) {
        return new AcceptanceRecordResponse(
                record.id(),
                record.workOrderId(),
                record.repairCycleId(),
                record.result(),
                record.comment(),
                record.reworkReason(),
                record.acceptedBy(),
                record.acceptedAt(),
                record.createdAt());
    }
}
