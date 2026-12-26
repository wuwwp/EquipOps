package com.equipops.permit;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.permit.PermitRepository.NewPermitCheck;
import com.equipops.permit.PermitRepository.PermitCheckRecord;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.permit.PermitRepository.WorkOrderLockRecord;
import com.equipops.permit.PermitRepository.WorkOrderScopeRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.WorkOrderAccessPolicy;
import com.equipops.shared.security.WorkOrderScope;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.workorder.InvalidTransitionException;

/**
 * Safety permit lifecycle: versioned snapshots, blocking/approval check
 * evaluation and role-scoped history. Write paths lock the work-order row
 * before reading the latest version so concurrent submissions serialize.
 */
@Service
public class SafetyPermitService {

    public static final String STATUS_ACCEPTED = "accepted";
    public static final String STATUS_RETURNED = "returned";
    public static final String RISK_FULL = "full";
    public static final String RISK_SIMPLIFIED = "simplified";
    public static final String RESULT_HOLD = "HOLD";
    public static final String RESULT_APPROVAL_REQUIRED = "APPROVAL_REQUIRED";
    public static final String RESULT_RELEASE = "RELEASE";
    public static final String CHECK_TYPE_BLOCKING = "blocking";
    public static final String CHECK_TYPE_APPROVAL = "approval";
    public static final String CHECK_PENDING = "pending";
    public static final String CHECK_SATISFIED = "satisfied";
    public static final String CHECK_FAILED = "failed";
    public static final String CHECK_APPROVED = "approved";
    public static final String CHECK_REJECTED = "rejected";
    public static final String ACTION_CONFIRM = "safety_confirm";
    public static final String ACTION_REVIEW = "safety_review";
    public static final String EXPECTED_STATES = "accepted/returned/paused/in_progress";

    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");
    private static final List<String> FULL_APPROVAL = List.of(
            "shutdown_window", "emergency_work_escalation");
    private static final List<String> SIMPLIFIED_BLOCKING = List.of("loto");
    private static final Set<String> ALL_KNOWN_CHECKS = buildAllKnownChecks();
    private static final Set<String> APPROVAL_CHECKS = Set.copyOf(FULL_APPROVAL);
    private static final int MAX_COMMENT_LENGTH = 500;
    private static final int MAX_AUDIT_REVIEW_COMMENT_LENGTH = 500;

    private final PermitRepository permitRepository;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final SafetyShiftProperties shiftProperties;

    public SafetyPermitService(PermitRepository permitRepository,
                               AuditRecorder auditRecorder,
                               Clock clock) {
        this(permitRepository, auditRecorder, clock, new SafetyShiftProperties());
    }

    @Autowired
    public SafetyPermitService(PermitRepository permitRepository,
                               AuditRecorder auditRecorder,
                               Clock clock,
                               SafetyShiftProperties shiftProperties) {
        this.permitRepository = permitRepository;
        this.auditRecorder = auditRecorder;
        this.clock = clock;
        this.shiftProperties = shiftProperties;
    }

    public SafetyPermitActionResult submitConfirmation(long workOrderId, String rawBody,
                                                       PermitActor actor, String ip) {
        if (actor == null || !"technician".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        SafetyConfirmationRequest request = parseRaw(rawBody, SafetyConfirmationRequest.class);
        ValidatedConfirmation confirmation = validateConfirmationStructure(request);

        WorkOrderLockRecord workOrder = permitRepository.lockWorkOrder(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireAssignedTechnician(actor, workOrder);
        if (!isPermitEditableStatus(workOrder.status())) {
            throw new InvalidTransitionException(
                    workOrderId, workOrder.status(), ACTION_CONFIRM, EXPECTED_STATES,
                    "工单当前状态不允许提交安全确认");
        }
        String riskLevel = riskLevelFor(workOrder.slaClass());
        List<String> requiredBlocking = requiredBlockingFor(riskLevel);
        Set<String> submittedCodes = new HashSet<>();
        confirmation.checks().forEach(check -> submittedCodes.add(check.code()));
        if (!submittedCodes.equals(new HashSet<>(requiredBlocking))) {
            throw ApiException.badRequest("checks 必须严格等于设备等级要求的检查项集合");
        }

        PermitRecord latest = permitRepository.findLatestPermit(workOrderId).orElse(null);
        int latestVersion = latest == null ? 0 : latest.version();
        if (confirmation.expectedVersion() != latestVersion) {
            throw versionConflict();
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        int newVersion = latestVersion + 1;
        Map<String, ValidatedCheck> inputByCode = new LinkedHashMap<>();
        confirmation.checks().forEach(check -> inputByCode.put(check.code(), check));
        List<NewPermitCheck> newChecks = new ArrayList<>();
        for (String code : requiredBlocking) {
            ValidatedCheck input = inputByCode.get(code);
            newChecks.add(new NewPermitCheck(
                    code, CHECK_TYPE_BLOCKING, true,
                    input.satisfied() ? CHECK_SATISFIED : CHECK_FAILED,
                    input.evidence(), actor.userId(), now,
                    null, null, null, now, now));
        }
        if (RISK_FULL.equals(riskLevel)) {
            for (String code : FULL_APPROVAL) {
                newChecks.add(new NewPermitCheck(
                        code, CHECK_TYPE_APPROVAL, true, CHECK_PENDING,
                        null, null, null, null, null, null, now, now));
            }
        }
        String result = evaluate(newChecks, riskLevel);
        Instant validFrom = RESULT_RELEASE.equals(result) ? now : null;
        Instant validUntil = RESULT_RELEASE.equals(result) ? shiftProperties.shiftEndFor(now) : null;
        PermitRecord permit = persist(
                workOrderId, newVersion, riskLevel, result, now, actor.userId(), newChecks,
                validFrom, validUntil);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("permit_version", latestVersion);
        before.put("permit_result", latest == null ? RESULT_HOLD : latest.result());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("permit_version", newVersion);
        after.put("permit_result", result);
        after.put("risk_level", riskLevel);
        after.put("checks", confirmation.checks().stream().map(check -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("check_code", check.code());
            item.put("decision", check.satisfied() ? CHECK_SATISFIED : CHECK_FAILED);
            return item;
        }).toList());
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.safety_confirmed", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));

        return new SafetyPermitActionResult(
                workOrderId, workOrder.orderNo(), workOrder.status(), permit);
    }

    public SafetyPermitActionResult review(long workOrderId, String rawBody, PermitActor actor, String ip) {
        if (actor == null || !"supervisor".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        SafetyReviewRequest request = parseRaw(rawBody, SafetyReviewRequest.class);
        ValidatedReview review = validateReviewStructure(request);

        WorkOrderLockRecord workOrder = permitRepository.lockWorkOrder(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (!isPermitEditableStatus(workOrder.status())) {
            throw new InvalidTransitionException(
                    workOrderId, workOrder.status(), ACTION_REVIEW, EXPECTED_STATES,
                    "工单当前状态不允许安全许可审批");
        }
        if (RISK_SIMPLIFIED.equals(riskLevelFor(workOrder.slaClass()))) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "C 类设备无需主管审批", Map.of(), null);
        }
        PermitRecord latest = permitRepository.findLatestPermit(workOrderId).orElse(null);
        if (latest == null || latest.version() != review.expectedVersion()) {
            throw versionConflict();
        }
        if (RISK_SIMPLIFIED.equals(latest.riskLevel())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "C 类设备无需主管审批", Map.of(), null);
        }
        Map<String, PermitCheckRecord> latestByCode = new LinkedHashMap<>();
        latest.checks().forEach(check -> latestByCode.put(check.checkCode(), check));
        Map<String, ValidatedDecision> decisionByCode = new LinkedHashMap<>();
        for (ValidatedDecision decision : review.decisions()) {
            PermitCheckRecord target = latestByCode.get(decision.code());
            if (target == null
                    || !CHECK_TYPE_APPROVAL.equals(target.checkType())
                    || !CHECK_PENDING.equals(target.status())) {
                throw ApiException.badRequest("decisions 必须仅针对最新版本待审批项");
            }
            decisionByCode.put(decision.code(), decision);
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        List<NewPermitCheck> newChecks = new ArrayList<>();
        for (PermitCheckRecord oldCheck : latest.checks()) {
            ValidatedDecision decision = decisionByCode.get(oldCheck.checkCode());
            if (decision != null) {
                newChecks.add(new NewPermitCheck(
                        oldCheck.checkCode(), oldCheck.checkType(), oldCheck.required(),
                        decision.approve() ? CHECK_APPROVED : CHECK_REJECTED,
                        oldCheck.evidence(), oldCheck.submittedBy(), oldCheck.submittedAt(),
                        actor.userId(), now, decision.comment(), now, now));
            } else {
                newChecks.add(new NewPermitCheck(
                        oldCheck.checkCode(), oldCheck.checkType(), oldCheck.required(),
                        oldCheck.status(), oldCheck.evidence(),
                        oldCheck.submittedBy(), oldCheck.submittedAt(),
                        oldCheck.reviewedBy(), oldCheck.reviewedAt(), oldCheck.reviewComment(),
                        now, now));
            }
        }
        int newVersion = latest.version() + 1;
        String result = evaluate(newChecks, latest.riskLevel());
        if (RESULT_RELEASE.equals(result) && !allRequiredChecksInEvaluationShift(
                newChecks, latest.riskLevel(), now)) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "班次已变化，请维修工重新确认检查项后再审批", Map.of(), null);
        }
        Instant validFrom = RESULT_RELEASE.equals(result) ? now : null;
        Instant validUntil = RESULT_RELEASE.equals(result) ? shiftProperties.shiftEndFor(now) : null;
        PermitRecord permit = persist(
                workOrderId, newVersion, latest.riskLevel(), result, now, actor.userId(), newChecks,
                validFrom, validUntil);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("permit_version", latest.version());
        before.put("permit_result", latest.result());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("permit_version", newVersion);
        after.put("permit_result", result);
        after.put("decisions", review.decisions().stream().map(decision -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("check_code", decision.code());
            item.put("decision", decision.approve() ? CHECK_APPROVED : CHECK_REJECTED);
            return item;
        }).toList());
        List<String> comments = review.decisions().stream()
                .map(ValidatedDecision::comment)
                .filter(Objects::nonNull)
                .toList();
        String joinedReviewComment = comments.isEmpty() ? null : String.join("; ", comments);
        TruncatedText reviewComment = truncateCodePoints(joinedReviewComment, MAX_AUDIT_REVIEW_COMMENT_LENGTH);
        after.put("review_comment", reviewComment.value());
        if (reviewComment.truncated()) {
            after.put("truncated_fields", List.of("review_comment"));
        }
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.safety_reviewed", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));

        return new SafetyPermitActionResult(
                workOrderId, workOrder.orderNo(), workOrder.status(), permit);
    }

    /**
     * Validates the latest permit version against the expected version and
     * requires RELEASE. The caller must already hold the work_order row lock in
     * its transaction; this method is the shared permit gate for start/continue
     * flows so version checks are not duplicated.
     */
    /**
     * Requires the latest permit version to be RELEASE without an expected
     * version from the client (used when pausing from accepted). The caller
     * must already hold the work_order row lock in its transaction.
     */
    public PermitRecord requireLatestReleased(long workOrderId) {
        PermitRecord latest = permitRepository.findLatestPermit(workOrderId).orElse(null);
        int latestVersion = latest == null ? 0 : latest.version();
        String permitResult = latest == null ? null : latest.result();
        if (latest == null || !RESULT_RELEASE.equals(latest.result())) {
            throw new PermitGateException(
                    "SAFETY_PERMIT_NOT_RELEASED",
                    "安全许可未放行",
                    latestVersion,
                    latestVersion,
                    permitResult);
        }
        return latest;
    }

    public PermitRecord requireReleased(long workOrderId, int expectedPermitVersion) {
        return requireReleased(workOrderId, expectedPermitVersion, clock.instant());
    }

    public PermitRecord requireReleased(long workOrderId, int expectedPermitVersion, Instant now) {
        PermitRecord latest = permitRepository.findLatestPermit(workOrderId).orElse(null);
        int latestVersion = latest == null ? 0 : latest.version();
        String permitResult = latest == null ? null : latest.result();
        if (latestVersion != expectedPermitVersion) {
            throw new PermitGateException(
                    "PERMIT_VERSION_CONFLICT",
                    "安全许可版本已变化，请刷新后重试",
                    expectedPermitVersion,
                    latestVersion,
                    permitResult);
        }
        if (latest == null || !RESULT_RELEASE.equals(latest.result())) {
            throw new PermitGateException(
                    "SAFETY_PERMIT_NOT_RELEASED",
                    "安全许可未放行",
                    expectedPermitVersion,
                    latestVersion,
                    permitResult);
        }
        if (latest.validFrom() == null || latest.validUntil() == null) {
            throw new PermitGateException(
                    "SAFETY_PERMIT_NOT_RELEASED",
                    "安全许可缺少有效期，请重新确认生成新版本",
                    expectedPermitVersion,
                    latestVersion,
                    permitResult);
        }
        if (now.isBefore(latest.validFrom()) || !now.isBefore(latest.validUntil())) {
            throw new PermitGateException(
                    "SAFETY_PERMIT_NOT_RELEASED",
                    "安全许可已失效，请重新确认生成新版本",
                    expectedPermitVersion,
                    latestVersion,
                    permitResult);
        }
        WorkOrderLockRecord workOrder = permitRepository.lockWorkOrder(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (!requiredChecksMatchCurrentAssignmentAndShift(
                latest, workOrder.slaClass(), workOrder.assignedTo())) {
            throw new PermitGateException(
                    "SAFETY_PERMIT_NOT_RELEASED",
                    "安全许可人员或检查依据不在当前班次，请重新评估",
                    expectedPermitVersion,
                    latestVersion,
                    permitResult);
        }
        return latest;
    }

    private boolean requiredChecksMatchCurrentAssignmentAndShift(
            PermitRecord permit, String slaClass, Long assignedTo) {
        if (assignedTo == null) {
            return false;
        }
        String riskLevel = riskLevelFor(slaClass);
        Map<String, PermitCheckRecord> byCode = new LinkedHashMap<>();
        permit.checks().forEach(check -> byCode.put(check.checkCode(), check));
        Instant evaluatedAt = permit.evaluatedAt();
        for (String code : requiredBlockingFor(riskLevel)) {
            PermitCheckRecord check = byCode.get(code);
            if (check == null
                    || !CHECK_TYPE_BLOCKING.equals(check.checkType())
                    || !CHECK_SATISFIED.equals(check.status())
                    || check.submittedBy() == null
                    || !check.submittedBy().equals(assignedTo)
                    || check.submittedAt() == null
                    || !shiftProperties.sameShift(check.submittedAt(), evaluatedAt)) {
                return false;
            }
        }
        if (RISK_FULL.equals(riskLevel)) {
            for (String code : FULL_APPROVAL) {
                PermitCheckRecord check = byCode.get(code);
                if (check == null
                        || !CHECK_TYPE_APPROVAL.equals(check.checkType())
                        || !CHECK_APPROVED.equals(check.status())
                        || check.reviewedAt() == null
                        || !shiftProperties.sameShift(check.reviewedAt(), evaluatedAt)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean allRequiredChecksInEvaluationShift(
            List<NewPermitCheck> checks, String riskLevel, Instant evaluatedAt) {
        Map<String, NewPermitCheck> byCode = new LinkedHashMap<>();
        checks.forEach(check -> byCode.put(check.checkCode(), check));
        for (String code : requiredBlockingFor(riskLevel)) {
            NewPermitCheck check = byCode.get(code);
            if (check == null
                    || check.submittedAt() == null
                    || !shiftProperties.sameShift(check.submittedAt(), evaluatedAt)) {
                return false;
            }
        }
        if (RISK_FULL.equals(riskLevel)) {
            for (String code : FULL_APPROVAL) {
                NewPermitCheck check = byCode.get(code);
                if (check == null
                        || check.reviewedAt() == null
                        || !shiftProperties.sameShift(check.reviewedAt(), evaluatedAt)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Generates a new permit version with every check reset to pending and
     * result HOLD (used when acceptance is rejected or transfers are approved).
     * The caller must already hold the work_order row lock in its transaction.
     */
    public PermitRecord resetToHold(long workOrderId, String slaClass, long createdBy, Instant now) {
        PermitRecord latest = permitRepository.findLatestPermit(workOrderId).orElse(null);
        int newVersion = (latest == null ? 0 : latest.version()) + 1;
        String riskLevel = latest == null ? riskLevelFor(slaClass) : latest.riskLevel();
        List<NewPermitCheck> newChecks = new ArrayList<>();
        if (latest != null && !latest.checks().isEmpty()) {
            for (PermitCheckRecord oldCheck : latest.checks()) {
                newChecks.add(new NewPermitCheck(
                        oldCheck.checkCode(), oldCheck.checkType(), oldCheck.required(), CHECK_PENDING,
                        null, null, null, null, null, null, now, now));
            }
        } else {
            for (String code : RISK_FULL.equals(riskLevel) ? FULL_BLOCKING : SIMPLIFIED_BLOCKING) {
                newChecks.add(new NewPermitCheck(
                        code, CHECK_TYPE_BLOCKING, true, CHECK_PENDING,
                        null, null, null, null, null, null, now, now));
            }
            if (RISK_FULL.equals(riskLevel)) {
                for (String code : FULL_APPROVAL) {
                    newChecks.add(new NewPermitCheck(
                            code, CHECK_TYPE_APPROVAL, true, CHECK_PENDING,
                            null, null, null, null, null, null, now, now));
                }
            }
        }
        return persist(workOrderId, newVersion, riskLevel, RESULT_HOLD, now, createdBy, newChecks,
                null, null);
    }

    public PermitHistory history(long workOrderId, PermitActor actor) {
        Role role = actor == null ? null : Role.fromClaim(actor.role()).orElse(null);
        if (role == null || role == Role.STOREKEEPER) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        WorkOrderScopeRecord record = permitRepository.findWorkOrderScope(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        WorkOrderScope scope = WorkOrderAccessPolicy.scopeFor(role, actor.userId(), actor.workshop());
        if (!WorkOrderAccessPolicy.canView(
                scope, record.workshop(), record.reporterId(), record.assignedTo(), false)) {
            throw ApiException.outOfScope("工单不存在");
        }
        List<PermitRecord> permits = permitRepository.findAllPermits(workOrderId);
        int latestVersion = permits.isEmpty() ? 0 : permits.getLast().version();
        return new PermitHistory(latestVersion, permits);
    }

    public void validateConfirmationRequest(long workOrderId, String rawBody, PermitActor actor) {
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        ValidatedConfirmation confirmation = validateConfirmationStructure(
                parseRaw(rawBody, SafetyConfirmationRequest.class));
        // Unlocked pre-check: only validate the SLA-class check set when the
        // work order exists and the current technician is its assignee. Missing
        // or out-of-scope work orders must not be distinguishable here through
        // 400 vs 404/class differences; the locked path remains authoritative
        // and returns a uniform 404.
        if (actor == null || !"technician".equals(actor.role())) {
            return;
        }
        permitRepository.findWorkOrderScope(workOrderId)
                .filter(scope -> WorkOrderAccessPolicy.isAssignedTo(
                        actor.userId(), scope.assignedTo()))
                .ifPresent(scope -> {
                    String riskLevel = riskLevelFor(scope.slaClass());
                    Set<String> required = new HashSet<>(requiredBlockingFor(riskLevel));
                    Set<String> submitted = new HashSet<>();
                    confirmation.checks().forEach(check -> submitted.add(check.code()));
                    if (!submitted.equals(required)) {
                        throw ApiException.badRequest("checks 必须严格等于设备等级要求的检查项集合");
                    }
                });
    }

    public void validateReviewRequest(long workOrderId, String rawBody) {
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        ValidatedReview review = validateReviewStructure(
                parseRaw(rawBody, SafetyReviewRequest.class));
        PermitRecord latest = permitRepository.findLatestPermit(workOrderId).orElse(null);
        // Unlocked pre-check: only reject a decision that is already decided in
        // the exact latest version (safe under concurrency; the locked path
        // remains authoritative). Version conflicts and simplified permits keep
        // their existing locked-path 409 semantics.
        if (latest != null
                && latest.version() == review.expectedVersion()
                && !RISK_SIMPLIFIED.equals(latest.riskLevel())) {
            Map<String, PermitCheckRecord> latestByCode = new LinkedHashMap<>();
            latest.checks().forEach(check -> latestByCode.put(check.checkCode(), check));
            for (ValidatedDecision decision : review.decisions()) {
                PermitCheckRecord target = latestByCode.get(decision.code());
                if (target == null
                        || !CHECK_TYPE_APPROVAL.equals(target.checkType())
                        || !CHECK_PENDING.equals(target.status())) {
                    throw ApiException.badRequest("decisions 必须仅针对最新版本待审批项");
                }
            }
        }
    }

    private static List<String> requiredBlockingFor(String riskLevel) {
        return RISK_FULL.equals(riskLevel) ? FULL_BLOCKING : SIMPLIFIED_BLOCKING;
    }

    private PermitRecord persist(long workOrderId, int version, String riskLevel, String result,
                                 Instant now, long actorId, List<NewPermitCheck> newChecks,
                                 Instant validFrom, Instant validUntil) {
        long permitId;
        try {
            permitId = permitRepository.insertPermit(
                    workOrderId, version, riskLevel, result, now, actorId, now, validFrom, validUntil);
        } catch (DuplicateKeyException exception) {
            throw versionConflict();
        }
        List<PermitCheckRecord> savedChecks = new ArrayList<>(newChecks.size());
        for (NewPermitCheck check : newChecks) {
            long checkId = permitRepository.insertPermitCheck(permitId, check);
            savedChecks.add(new PermitCheckRecord(
                    checkId, permitId, check.checkCode(), check.checkType(), check.required(),
                    check.status(), check.evidence(),
                    check.submittedBy(), check.submittedAt(),
                    check.reviewedBy(), check.reviewedAt(), check.reviewComment(),
                    check.createdAt(), check.updatedAt()));
        }
        return new PermitRecord(
                permitId, workOrderId, version, riskLevel, result, now, actorId, now,
                validFrom, validUntil, savedChecks);
    }

    private ValidatedConfirmation validateConfirmationStructure(SafetyConfirmationRequest request) {
        if (request == null || request.expected_version() == null || request.expected_version() < 0) {
            throw ApiException.badRequest("expected_version 不合法");
        }
        if (request.checks() == null || request.checks().isEmpty()) {
            throw ApiException.badRequest("checks 必填");
        }
        Set<String> seen = new HashSet<>();
        List<ValidatedCheck> checks = new ArrayList<>();
        for (SafetyCheckInput input : request.checks()) {
            if (input == null || input.check_code() == null || input.check_code().isBlank()) {
                throw ApiException.badRequest("check_code 必填");
            }
            if (!ALL_KNOWN_CHECKS.contains(input.check_code())
                    || APPROVAL_CHECKS.contains(input.check_code())) {
                throw ApiException.badRequest("check_code 不合法");
            }
            if (input.satisfied() == null) {
                throw ApiException.badRequest("satisfied 必填");
            }
            if (!seen.add(input.check_code())) {
                throw ApiException.badRequest("checks 存在重复检查项");
            }
            checks.add(new ValidatedCheck(input.check_code(), input.satisfied(), input.evidence()));
        }
        return new ValidatedConfirmation(request.expected_version(), checks);
    }

    private ValidatedReview validateReviewStructure(SafetyReviewRequest request) {
        if (request == null || request.expected_version() == null || request.expected_version() < 0) {
            throw ApiException.badRequest("expected_version 不合法");
        }
        if (request.decisions() == null || request.decisions().isEmpty()) {
            throw ApiException.badRequest("decisions 必填");
        }
        Set<String> seen = new HashSet<>();
        List<ValidatedDecision> decisions = new ArrayList<>();
        for (SafetyDecisionInput input : request.decisions()) {
            if (input == null || input.check_code() == null || input.check_code().isBlank()) {
                throw ApiException.badRequest("check_code 必填");
            }
            if (!APPROVAL_CHECKS.contains(input.check_code())) {
                throw ApiException.badRequest("check_code 不合法");
            }
            boolean approve;
            if ("approve".equals(input.decision())) {
                approve = true;
            } else if ("reject".equals(input.decision())) {
                approve = false;
            } else {
                throw ApiException.badRequest("decision 不合法");
            }
            if (input.comment() != null && codePointLength(input.comment()) > MAX_COMMENT_LENGTH) {
                throw ApiException.badRequest("comment 超过最大长度");
            }
            if (!seen.add(input.check_code())) {
                throw ApiException.badRequest("decisions 存在重复检查项");
            }
            decisions.add(new ValidatedDecision(input.check_code(), approve, input.comment()));
        }
        return new ValidatedReview(request.expected_version(), decisions);
    }

    private <T> T parseRaw(String rawBody, Class<T> type) {
        return StrictJson.bind(rawBody, type);
    }

    private static String evaluate(List<NewPermitCheck> checks, String riskLevel) {
        Set<String> requiredBlocking = new HashSet<>(requiredBlockingFor(riskLevel));
        Map<String, NewPermitCheck> byCode = new LinkedHashMap<>();
        checks.forEach(check -> byCode.put(check.checkCode(), check));
        boolean blockingSatisfied = requiredBlocking.stream().allMatch(code -> {
            NewPermitCheck check = byCode.get(code);
            return check != null
                    && CHECK_TYPE_BLOCKING.equals(check.checkType())
                    && CHECK_SATISFIED.equals(check.status());
        });
        if (!blockingSatisfied) {
            return RESULT_HOLD;
        }
        if (RISK_FULL.equals(riskLevel)) {
            boolean approvalsApproved = FULL_APPROVAL.stream().allMatch(code -> {
                NewPermitCheck check = byCode.get(code);
                return check != null
                        && CHECK_TYPE_APPROVAL.equals(check.checkType())
                        && CHECK_APPROVED.equals(check.status());
            });
            return approvalsApproved ? RESULT_RELEASE : RESULT_APPROVAL_REQUIRED;
        }
        return RESULT_RELEASE;
    }

    private static void requireAssignedTechnician(PermitActor actor, WorkOrderLockRecord workOrder) {
        if (!WorkOrderAccessPolicy.isAssignedTo(actor.userId(), workOrder.assignedTo())) {
            throw ApiException.outOfScope("工单不存在");
        }
    }

    private static boolean isPermitEditableStatus(String status) {
        return STATUS_ACCEPTED.equals(status)
                || STATUS_RETURNED.equals(status)
                || "paused".equals(status)
                || "in_progress".equals(status);
    }

    private static Set<String> buildAllKnownChecks() {
        Set<String> checks = new HashSet<>(FULL_BLOCKING);
        checks.addAll(FULL_APPROVAL);
        return Set.copyOf(checks);
    }

    private static String riskLevelFor(String slaClass) {
        return "C".equals(slaClass) ? RISK_SIMPLIFIED : RISK_FULL;
    }

    private static ApiException versionConflict() {
        return new ApiException(
                HttpStatus.CONFLICT,
                "PERMIT_VERSION_CONFLICT",
                "安全许可版本已变化，请刷新后重试",
                Map.of(),
                null);
    }

    private static int codePointLength(String value) {
        return value.codePointCount(0, value.length());
    }

    private static TruncatedText truncateCodePoints(String value, int maxCodePoints) {
        if (value == null) {
            return new TruncatedText(null, false);
        }
        if (value.codePointCount(0, value.length()) <= maxCodePoints) {
            return new TruncatedText(value, false);
        }
        int endIndex = value.offsetByCodePoints(0, maxCodePoints);
        return new TruncatedText(value.substring(0, endIndex), true);
    }

    private record TruncatedText(String value, boolean truncated) {
    }

    public record SafetyPermitActionResult(
            long workOrderId,
            String orderNo,
            String status,
            PermitRecord permit) {
    }

    public record PermitHistory(
            int latestVersion,
            List<PermitRecord> permits) {
    }

    private record ValidatedCheck(String code, boolean satisfied, String evidence) {
    }

    private record ValidatedDecision(String code, boolean approve, String comment) {
    }

    private record ValidatedConfirmation(int expectedVersion, List<ValidatedCheck> checks) {
    }

    private record ValidatedReview(int expectedVersion, List<ValidatedDecision> decisions) {
    }
}
