package com.equipops.intake;

import java.time.Instant;

public record AlarmRecoveryResult(
        String equipmentCode,
        String faultTypeCode,
        Long episodeId,
        String status,
        Instant recoveredAt,
        boolean recovered,
        boolean duplicate) {
}