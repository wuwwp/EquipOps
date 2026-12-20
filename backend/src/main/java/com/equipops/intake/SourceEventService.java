package com.equipops.intake;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.intake.IntakeRepository.SourceEventPage;
import com.equipops.intake.IntakeRepository.SourceEventReviewState;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.TraceIdFilter;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Suspicious duplicate queue and supervisor dedup review.
 */
@Service
public class SourceEventService {

    public static final String STATUS_NONE = "none";
    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_RESOLVED_MERGED = "resolved_merged";
    public static final String STATUS_RESOLVED_SEPARATE = "resolved_separate";

    private static final Set<String> ALLOWED_STATUSES = Set.of(
            STATUS_NONE, STATUS_PENDING, STATUS_RESOLVED_MERGED, STATUS_RESOLVED_SEPARATE);
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_COMMENT_LENGTH = 500;

    private final IntakeRepository intakeRepository;
    private final AuditRecorder auditRecorder;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public SourceEventService(IntakeRepository intakeRepository,
                              AuditRecorder auditRecorder,
                              JsonMapper jsonMapper,
                              Clock clock) {
        this.intakeRepository = intakeRepository;
        this.auditRecorder = auditRecorder;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    public PageResult list(String dedupReviewStatus, int page, int size) {
        String status = dedupReviewStatus == null ? STATUS_PENDING : dedupReviewStatus;
        if (!ALLOWED_STATUSES.contains(status)) {
            throw ApiException.badRequest("dedup_review_status 不合法");
        }
        if (page < 1 || size < 1 || size > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("分页参数不合法");
        }
        SourceEventPage result = intakeRepository.findSourceEvents(status, page, size);
        return new PageResult(result.items(), page, size, result.total());
    }

    public ReviewResult review(long eventRowId, String rawBody, IntakeActor actor, String ip) {
        if (actor == null || !"supervisor".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (eventRowId < 1) {
            throw ApiException.badRequest("event_row_id 不合法");
        }
        DedupReviewRequest request = parseAndValidateReviewRequest(rawBody);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        SourceEventReviewState state = intakeRepository.lockSourceEventForReview(eventRowId)
                .orElseThrow(() -> ApiException.notFound("来源事件不存在"));
        if (!STATUS_PENDING.equals(state.dedupReviewStatus())) {
            throw invalidTransition();
        }
        boolean updated = intakeRepository.markSourceEventReviewed(
                eventRowId, request.decision(), actor.userId(), now, request.comment());
        if (!updated) {
            throw invalidTransition();
        }

        Map<String, Object> before = Map.of("dedup_review_status", STATUS_PENDING);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("dedup_review_status", request.decision());
        after.put("review_comment", request.comment());
        auditRecorder.record(new AuditEntry(
                actor.userId(),
                actor.role(),
                "work_order.dedup_reviewed",
                "work_order",
                state.workOrderId(),
                before,
                after,
                TraceIdFilter.currentTraceId(),
                ip,
                now));
        return new ReviewResult(
                eventRowId,
                state.workOrderId(),
                request.decision(),
                actor.userId(),
                now,
                request.comment());
    }

    public void validateReviewRequest(String rawBody) {
        parseAndValidateReviewRequest(rawBody);
    }

    private DedupReviewRequest parseAndValidateReviewRequest(String rawBody) {
        DedupReviewRequest request = parseReviewRequest(rawBody);
        if (request.decision() == null
                || (!STATUS_RESOLVED_MERGED.equals(request.decision())
                && !STATUS_RESOLVED_SEPARATE.equals(request.decision()))) {
            throw ApiException.badRequest("decision 不合法");
        }
        if (request.comment() == null || request.comment().isBlank()
                || codePointLength(request.comment()) > MAX_COMMENT_LENGTH) {
            throw ApiException.badRequest("comment 必填且不超过 500 字");
        }
        return request;
    }

    private DedupReviewRequest parseReviewRequest(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw ApiException.badRequest("请求参数不合法");
        }
        try {
            DedupReviewRequest parsed = jsonMapper.readValue(rawBody, DedupReviewRequest.class);
            if (parsed == null) {
                throw ApiException.badRequest("请求参数不合法");
            }
            return parsed;
        } catch (JacksonException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }
    }

    private static ApiException invalidTransition() {
        return new ApiException(
                HttpStatus.CONFLICT,
                "INVALID_TRANSITION",
                "来源事件当前状态不允许裁决",
                Map.of(),
                null);
    }

    private static int codePointLength(String value) {
        return value.codePointCount(0, value.length());
    }

    public record PageResult(java.util.List<IntakeRepository.SourceEventView> items,
                             int page, int size, long total) {
    }

    public record ReviewResult(
            long eventRowId,
            long workOrderId,
            String dedupReviewStatus,
            long reviewedBy,
            Instant reviewedAt,
            String reviewComment) {
    }
}
