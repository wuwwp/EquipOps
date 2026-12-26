package com.equipops.workorder;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.equipops.identity.UserAccount;
import com.equipops.identity.UserRepository;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.WorkOrderAccessPolicy;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.StrictRequestBody;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.sla.SlaService;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;

/**
 * Dispatch and accept transitions. Both lock the work-order row first, apply a
 * conditional status update, then write status history and audit in the same
 * transaction.
 */
@Service
public class WorkOrderActionService {

    public static final String STATUS_PENDING_DISPATCH = "pending_dispatch";
    public static final String STATUS_ASSIGNED = "assigned";
    public static final String STATUS_ACCEPTED = "accepted";
    public static final String ACTION_DISPATCH = "dispatch";
    public static final String ACTION_ACCEPT = "accept";

    private final WorkOrderRepository workOrderRepository;
    private final UserRepository userRepository;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final SlaService slaService;

    public WorkOrderActionService(WorkOrderRepository workOrderRepository,
                                  UserRepository userRepository,
                                  AuditRecorder auditRecorder,
                                  Clock clock) {
        this(workOrderRepository, userRepository, auditRecorder, clock, null);
    }

    @Autowired
    public WorkOrderActionService(WorkOrderRepository workOrderRepository,
                                  UserRepository userRepository,
                                  AuditRecorder auditRecorder,
                                  Clock clock,
                                  SlaService slaService) {
        this.workOrderRepository = workOrderRepository;
        this.userRepository = userRepository;
        this.auditRecorder = auditRecorder;
        this.clock = clock;
        this.slaService = slaService;
    }

    public WorkOrderActionResult dispatch(long workOrderId, String rawBody, WorkOrderActor actor, String ip) {
        if (actor == null || !"supervisor".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        DispatchRequest request = parseDispatchRequest(rawBody);
        if (request.technician_id() == null || request.technician_id() < 1) {
            throw ApiException.badRequest("technician_id 不合法");
        }
        UserAccount technician = userRepository.findById(request.technician_id()).orElse(null);
        if (technician == null || technician.role() != Role.TECHNICIAN || !technician.enabled()) {
            throw ApiException.badRequest("technician_id 必须为启用的维修工");
        }
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (!STATUS_PENDING_DISPATCH.equals(state.status())) {
            throw invalidTransition(workOrderId, state.status(), ACTION_DISPATCH, STATUS_PENDING_DISPATCH,
                    "工单当前状态不允许派单");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        int updated = workOrderRepository.updateDispatched(
                workOrderId, technician.id(), actor.userId(), now, now);
        if (updated != 1) {
            throw invalidTransition(workOrderId, state.status(), ACTION_DISPATCH, STATUS_PENDING_DISPATCH,
                    "工单当前状态不允许派单");
        }
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, STATUS_PENDING_DISPATCH, STATUS_ASSIGNED, actor.userId(), now);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", state.status());
        before.put("assigned_to", state.assignedTo());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_ASSIGNED);
        after.put("assigned_to", technician.id());
        after.put("assigned_by", actor.userId());
        after.put("assigned_at", now);
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.dispatched", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));

        return new WorkOrderActionResult(
                workOrderId, state.orderNo(), STATUS_ASSIGNED,
                technician.id(), now, state.acceptedAt(), now);
    }

    public void validateDispatchRequest(long workOrderId, String rawBody) {
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        DispatchRequest request = parseDispatchRequest(rawBody);
        if (request.technician_id() == null || request.technician_id() < 1) {
            throw ApiException.badRequest("technician_id 不合法");
        }
    }

    public void validateAcceptRequest(long workOrderId, String rawBody) {
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        StrictRequestBody.requireEmpty(rawBody);
    }

    public WorkOrderActionResult accept(long workOrderId, WorkOrderActor actor, String ip) {
        if (actor == null || !"technician".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireAssignedTechnician(actor, state);
        if (!STATUS_ASSIGNED.equals(state.status())) {
            throw invalidTransition(workOrderId, state.status(), ACTION_ACCEPT, STATUS_ASSIGNED,
                    "工单当前状态不允许接单");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        int updated = workOrderRepository.updateAccepted(workOrderId, actor.userId(), now, now);
        if (updated != 1) {
            throw invalidTransition(workOrderId, state.status(), ACTION_ACCEPT, STATUS_ASSIGNED,
                    "工单当前状态不允许接单");
        }
        if (slaService != null) {
            slaService.recordResponseAtAcceptance(workOrderId);
        }
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, STATUS_ASSIGNED, STATUS_ACCEPTED, actor.userId(), now);
        Instant acceptedAt = state.acceptedAt() == null ? now : state.acceptedAt();

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", state.status());
        before.put("accepted_at", state.acceptedAt());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_ACCEPTED);
        after.put("accepted_at", acceptedAt);
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.accepted", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));

        return new WorkOrderActionResult(
                workOrderId, state.orderNo(), STATUS_ACCEPTED,
                state.assignedTo(), state.assignedAt(), acceptedAt, now);
    }

    public void recordTransitionRejected(InvalidTransitionException exception, WorkOrderActor actor, String ip) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", exception.currentStatus());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("attempted_action", exception.attemptedAction());
        after.put("expected_from", exception.expectedFrom());
        after.put("to_status", null);
        after.put("error_code", "INVALID_TRANSITION");
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.transition_rejected", "work_order", exception.workOrderId(),
                before, after, TraceIdFilter.currentTraceId(), ip, now));
    }

    private static void requireAssignedTechnician(WorkOrderActor actor, WorkOrderActionState state) {
        if (!WorkOrderAccessPolicy.isAssignedTo(actor.userId(), state.assignedTo())) {
            throw ApiException.outOfScope("工单不存在");
        }
    }

    private DispatchRequest parseDispatchRequest(String rawBody) {
        return StrictJson.bind(rawBody, DispatchRequest.class);
    }

    private static InvalidTransitionException invalidTransition(long workOrderId, String currentStatus,
                                                                 String attemptedAction, String expectedFrom,
                                                                 String message) {
        return new InvalidTransitionException(
                workOrderId, currentStatus, attemptedAction, expectedFrom, message);
    }
}
