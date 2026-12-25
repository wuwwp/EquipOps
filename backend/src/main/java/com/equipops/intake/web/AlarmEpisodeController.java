package com.equipops.intake.web;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.intake.AlarmEpisodeService;

@RestController
@RequestMapping("/api/alarm-episodes")
public class AlarmEpisodeController {

    private final AlarmEpisodeService alarmEpisodeService;

    public AlarmEpisodeController(AlarmEpisodeService alarmEpisodeService) {
        this.alarmEpisodeService = alarmEpisodeService;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('alarm_episode:read')")
    public AlarmEpisodeListResponse listAlarmEpisodes(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "equipment_id", required = false) Long equipmentId,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return AlarmEpisodeListResponse.from(
                alarmEpisodeService.list(status, equipmentId, page, size));
    }
}