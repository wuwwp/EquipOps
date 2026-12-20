package com.equipops.repair.web;

import java.time.Instant;

import com.equipops.repair.RepairRepository.RepairCycleRecord;

public record RepairCycleResponse(
        long id,
        long work_order_id,
        int cycle_no,
        Instant started_at,
        Instant ended_at,
        long pause_seconds,
        boolean is_rework,
        Instant created_at,
        RepairRecordResponse repair_record) {

    public static RepairCycleResponse from(RepairCycleRecord cycle, RepairRecordResponse repairRecord) {
        return new RepairCycleResponse(
                cycle.id(),
                cycle.workOrderId(),
                cycle.cycleNo(),
                cycle.startedAt(),
                cycle.endedAt(),
                cycle.pauseSeconds(),
                cycle.isRework(),
                cycle.createdAt(),
                repairRecord);
    }
}
