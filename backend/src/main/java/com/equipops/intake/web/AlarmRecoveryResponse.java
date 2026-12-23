package com.equipops.intake.web;

import java.time.Instant;

import com.equipops.intake.AlarmRecoveryResult;

public record AlarmRecoveryResponse(
        String equipment_code,
        String fault_type_code,
        Long episode_id,
        String status,
        Instant recovered_at,
        boolean recovered,
        boolean duplicate) {

    public static AlarmRecoveryResponse from(AlarmRecoveryResult result) {
        return new AlarmRecoveryResponse(
                result.equipmentCode(),
                result.faultTypeCode(),
                result.episodeId(),
                result.status(),
                result.recoveredAt(),
                result.recovered(),
                result.duplicate());
    }
}