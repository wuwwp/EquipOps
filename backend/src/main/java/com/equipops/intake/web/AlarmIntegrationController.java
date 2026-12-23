package com.equipops.intake.web;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.intake.AlarmEpisodeService;
import com.equipops.intake.AlarmKeyAuthenticator;
import com.equipops.intake.AlarmRateLimiter;
import com.equipops.intake.IntakeResult;
import com.equipops.intake.IntakeService;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.idempotency.IdempotencyTransactionRunner;
import com.equipops.shared.idempotency.TransactionLockRetry;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictRequestBody;
import com.equipops.shared.web.TraceIdFilter;

@RestController
@RequestMapping("/api/integrations")
public class AlarmIntegrationController {

    static final String ALARM_KEY_HEADER = "X-Alarm-Key";

    private final AlarmKeyAuthenticator authenticator;
    private final AlarmRateLimiter rateLimiter;
    private final AuditRecorder auditRecorder;
    private final IdempotencyTransactionRunner transactionRunner;
    private final IntakeService intakeService;
    private final AlarmEpisodeService alarmEpisodeService;
    private final Clock clock;

    public AlarmIntegrationController(AlarmKeyAuthenticator authenticator,
                                      AlarmRateLimiter rateLimiter,
                                      AuditRecorder auditRecorder,
                                      IdempotencyTransactionRunner transactionRunner,
                                      IntakeService intakeService,
                                      AlarmEpisodeService alarmEpisodeService,
                                      Clock clock) {
        this.authenticator = authenticator;
        this.rateLimiter = rateLimiter;
        this.auditRecorder = auditRecorder;
        this.transactionRunner = transactionRunner;
        this.intakeService = intakeService;
        this.alarmEpisodeService = alarmEpisodeService;
        this.clock = clock;
    }

    @PostMapping("/alarms")
    public ResponseEntity<IntakeResultResponse> receiveAlarm(
            @RequestHeader(name = ALARM_KEY_HEADER, required = false) String alarmKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            HttpServletRequest httpRequest) {
        String ip = httpRequest.getRemoteAddr();
        if (authenticator.matches(alarmKey)) {
            String rawBody = StrictRequestBody.decode(rawBodyBytes);
            rateLimiter.reset(ip);
            IntakeResult result = TransactionLockRetry.inReadCommittedWithRetry(
                    transactionRunner,
                    () -> intakeService.handleIntegrationAlarm(rawBody, ip),
                    "POST /api/integrations/alarms");
            return ResponseEntity.status(result.status()).body(IntakeResultResponse.from(result));
        }
        String reason = alarmKey == null || alarmKey.isBlank() ? "missing_key" : "invalid_key";
        AlarmRateLimiter.RateLimitResult limit = rateLimiter.tryAcquireFailure(ip);
        if (!limit.allowed()) {
            recordAuthFailure("rate_limited", ip);
            throw ApiException.tooManyRequests(
                    "AUTH_RATE_LIMITED", "告警接收请求过于频繁，请稍后重试", limit.retryAfterSeconds());
        }
        recordAuthFailure(reason, ip);
        throw ApiException.unauthorized("告警接收密钥无效");
    }

    @PostMapping("/alarms/recovery")
    public ResponseEntity<AlarmRecoveryResponse> receiveRecovery(
            @RequestHeader(name = ALARM_KEY_HEADER, required = false) String alarmKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            HttpServletRequest httpRequest) {
        String ip = httpRequest.getRemoteAddr();
        if (authenticator.matches(alarmKey)) {
            String rawBody = StrictRequestBody.decode(rawBodyBytes);
            rateLimiter.reset(ip);
            var result = TransactionLockRetry.inReadCommittedWithRetry(
                    transactionRunner,
                    () -> alarmEpisodeService.recover(rawBody, ip),
                    "POST /api/integrations/alarms/recovery");
            return ResponseEntity.status(200).body(AlarmRecoveryResponse.from(result));
        }
        handleAlarmAuthFailure(alarmKey, ip);
        throw new IllegalStateException("unreachable");
    }

    private void handleAlarmAuthFailure(String alarmKey, String ip) {
        String reason = alarmKey == null || alarmKey.isBlank() ? "missing_key" : "invalid_key";
        AlarmRateLimiter.RateLimitResult limit = rateLimiter.tryAcquireFailure(ip);
        if (!limit.allowed()) {
            recordAuthFailure("rate_limited", ip);
            throw ApiException.tooManyRequests(
                    "AUTH_RATE_LIMITED", "告警接收请求过于频繁，请稍后重试", limit.retryAfterSeconds());
        }
        recordAuthFailure(reason, ip);
        throw ApiException.unauthorized("告警接收密钥无效");
    }

    private void recordAuthFailure(String reason, String ip) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("reason", reason);
        auditRecorder.record(new AuditEntry(
                null,
                null,
                "alarm.auth_failed",
                "integration",
                null,
                Map.of(),
                after,
                TraceIdFilter.currentTraceId(),
                ip,
                now));
    }
}
