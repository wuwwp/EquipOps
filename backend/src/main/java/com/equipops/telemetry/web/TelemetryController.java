package com.equipops.telemetry.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.telemetry.TelemetryQueryService;

@RestController
@RequestMapping("/api")
public class TelemetryController {

    private final TelemetryQueryService telemetryQueryService;

    public TelemetryController(TelemetryQueryService telemetryQueryService) {
        this.telemetryQueryService = telemetryQueryService;
    }

    @GetMapping("/telemetry/latest")
    public TelemetryLatestResponse latest() {
        return telemetryQueryService.latest();
    }

    @GetMapping("/equipment/{id}/telemetry")
    public TelemetryHistoryResponse history(
            @PathVariable long id,
            @RequestParam(name = "limit", defaultValue = "60") int limit) {
        return telemetryQueryService.history(id, limit);
    }
}