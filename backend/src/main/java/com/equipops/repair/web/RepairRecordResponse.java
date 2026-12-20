package com.equipops.repair.web;

import java.math.BigDecimal;
import java.time.Instant;

import com.equipops.repair.RepairRepository.RepairRecordRecord;

public record RepairRecordResponse(
        long id,
        long work_order_id,
        long repair_cycle_id,
        String cause,
        String measures,
        String test_result,
        BigDecimal labor_hours,
        long submitted_by,
        Instant submitted_at,
        Instant created_at,
        Instant updated_at) {

    public static RepairRecordResponse from(RepairRecordRecord record) {
        if (record == null) {
            return null;
        }
        return new RepairRecordResponse(
                record.id(),
                record.workOrderId(),
                record.repairCycleId(),
                record.cause(),
                record.measures(),
                record.testResult(),
                record.laborHours(),
                record.submittedBy(),
                record.submittedAt(),
                record.createdAt(),
                record.updatedAt());
    }
}
