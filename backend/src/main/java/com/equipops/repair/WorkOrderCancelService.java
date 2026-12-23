package com.equipops.repair;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.downtime.DowntimeRepository;
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.downtime.EquipmentStatusRules;
import com.equipops.inventory.InventoryService;
import com.equipops.inventory.InventoryService.CancelClosureResult;
import com.equipops.inventory.InventoryService.CancelPendingReturn;
import com.equipops.repair.RepairRepository.PauseRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.time.TimeIntervals;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

/**
 * Supervisor cancellation with its same-transaction closure: pause interval
 * close-out, reservation release + automatic return, downtime primary
 * reassignment/end and status history/audit. Row locks follow the frozen
 * order: unlocked work-order read -> equipment lock -> work_order lock ->
 * spare_part (id asc) -> spare_part_reservation (id asc), then re-check the
 * status, repair-cycle and downtime linkage under those locks.
 */
@Service
public class WorkOrderCancelService {

    public static final String STATUS_PENDING_DISPATCH = "pending_dispatch";
    public static final String STATUS_ASSIGNED = "assigned";
    public static final String STATUS_ACCEPTED = "accepted";
    public static final String STATUS_PAUSED = "paused";
    public static final String STATUS_CANCELLED = "cancelled";
    public static final String ACTION_CANCEL = "cancel";
    public static final String EXPECTED_CANCEL_STATES = "pending_dispatch/assigned/accepted/paused";
    public static final String DOWNTIME_RESULT_ENDED = "ended";
    public static final String DOWNTIME_RESULT_PRIMARY_REASSIGNED = "primary_reassigned";
    public static final String DOWNTIME_RESULT_ACTIVE = "active";
    public static final String DOWNTIME_RESULT_NONE = "none";
    private static final Set<String> CANCELLABLE_STATUSES = Set.of(
            STATUS_PENDING_DISPATCH, STATUS_ASSIGNED, STATUS_ACCEPTED, STATUS_PAUSED);
    private static final int MAX_REASON_CODE_POINTS = 500;

    private final WorkOrderRepository workOrderRepository;
    private final CatalogRepository catalogRepository;
    private final DowntimeRepository downtimeRepository;
    private final RepairRepository repairRepository;
    private final InventoryService inventoryService;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public WorkOrderCancelService(WorkOrderRepository workOrderRepository,
                                  CatalogRepository catalogRepository,
                                  DowntimeRepository downtimeRepository,
                                  RepairRepository repairRepository,
                                  InventoryService inventoryService,
                                  AuditRecorder auditRecorder,
                                  Clock clock) {
        this.workOrderRepository = workOrderRepository;
        this.catalogRepository = catalogRepository;
        this.downtimeRepository = downtimeRepository;
        this.repairRepository = repairRepository;
        this.inventoryService = inventoryService;
        this.auditRecorder = auditRecorder;
        this.clock = clock;
    }

    public void validateCancelRequest(long workOrderId, String rawBody) {
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        parseCancelRequest(rawBody);
    }

    public CancelResult cancel(long workOrderId, String rawBody, WorkOrderActor actor, String ip) {
        if (actor == null || !"supervisor".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        String reason = parseCancelRequest(rawBody);

        WorkOrderRecord preLock = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        EquipmentRecord lockedEquipment = catalogRepository.lockEquipmentById(preLock.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (!CANCELLABLE_STATUSES.contains(state.status())
                || repairRepository.findLatestCycle(workOrderId).isPresent()) {
            throw invalidTransition(workOrderId, state.status());
        }
        String fromStatus = state.status();
        boolean paused = STATUS_PAUSED.equals(fromStatus);

        // Lock phase: equipment -> work_order are already locked; acquire all
        // relevant spare_part -> reservation -> open pause -> active downtime
        // locks before reading the single operation time.
        InventoryService.CancelClosurePlan closurePlan = inventoryService.prepareCancelClosure(workOrderId);
        Optional<PauseRecord> openPause = paused
                ? repairRepository.findOpenPauseForUpdate(workOrderId)
                : Optional.empty();
        Optional<DowntimeRecord> activeDowntime =
                downtimeRepository.findActiveByEquipmentIdForUpdate(lockedEquipment.id());

        // Execution phase: one unified lock-phase time for pause closure,
        // reservation closure, status history, cancellation and downtime.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        CancelClosureResult closure = inventoryService.executeCancelClosure(
                closurePlan, actor.userId(), actor.role(), TraceIdFilter.currentTraceId(), ip, now);

        if (openPause.isPresent()) {
            long durationSeconds = TimeIntervals.durationSeconds(
                    openPause.get().startedAt(), now,
                    "work_order_pause id=" + openPause.get().id() + " work_order_id=" + workOrderId);
            int closed = repairRepository.closePause(openPause.get().id(), now, durationSeconds);
            if (closed != 1) {
                throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                        "暂停区间已闭合", Map.of(), null);
            }
        }
        int updated = workOrderRepository.updateCancelled(
                workOrderId, fromStatus, reason, paused ? now : null, now);
        if (updated != 1) {
            throw invalidTransition(workOrderId, state.status());
        }
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, fromStatus, STATUS_CANCELLED, actor.userId(), now);

        DowntimeOutcome downtimeOutcome = handleDowntime(
                workOrderId, lockedEquipment.id(), lockedEquipment.status(), activeDowntime, now);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", fromStatus);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_CANCELLED);
        after.put("cancel_reason", reason);
        after.put("pause_closed", paused);
        after.put("released_reservation_ids", closure.releasedReservationIds());
        List<Map<String, Object>> pendingReturns = new ArrayList<>();
        for (CancelPendingReturn item : closure.pendingReturns()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("reservation_id", item.reservationId());
            entry.put("part_id", item.partId());
            entry.put("part_code", item.partCode());
            entry.put("part_name", item.partName());
            entry.put("unit", item.unit());
            entry.put("quantity", item.quantity());
            pendingReturns.add(entry);
        }
        after.put("pending_returns", pendingReturns);
        after.put("downtime_result", downtimeOutcome.result());
        after.put("equipment_status", downtimeOutcome.equipmentStatus());
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(), "work_order.cancelled",
                "work_order", workOrderId, before, after,
                TraceIdFilter.currentTraceId(), ip, now));
        return new CancelResult(workOrderId, state.orderNo(), STATUS_CANCELLED, reason, now,
                closure.releasedReservationIds(), closure.pendingReturns());
    }

    private DowntimeOutcome handleDowntime(long workOrderId, long equipmentId,
                                           String currentEquipmentStatus,
                                           Optional<DowntimeRecord> activeDowntime, Instant now) {
        if (activeDowntime.isEmpty()) {
            return new DowntimeOutcome(DOWNTIME_RESULT_NONE, currentEquipmentStatus);
        }
        DowntimeRecord downtime = activeDowntime.get();
        Optional<String> relation = downtimeRepository.findRelationType(downtime.id(), workOrderId);
        if (relation.isEmpty()) {
            return new DowntimeOutcome(DOWNTIME_RESULT_NONE, currentEquipmentStatus);
        }
        boolean otherActive = downtimeRepository.hasOtherActiveWorkOrder(downtime.id(), workOrderId);
        if (!otherActive) {
            TimeIntervals.requireOrdered(downtime.startedAt(), now,
                    "downtime id=" + downtime.id() + " work_order_id=" + workOrderId);
            int ended = downtimeRepository.endActiveDowntime(downtime.id(), now);
            if (ended != 1) {
                throw new IllegalStateException("活跃停机结束条件更新失败: downtime_id=" + downtime.id());
            }
            String equipmentStatus = EquipmentStatusRules.recalculate(
                    catalogRepository, downtimeRepository, equipmentId,
                    currentEquipmentStatus, workOrderId, now);
            return new DowntimeOutcome(DOWNTIME_RESULT_ENDED, equipmentStatus);
        }
        String result = DOWNTIME_RESULT_ACTIVE;
        if ("primary".equals(relation.get())) {
            int demoted = downtimeRepository.updateRelationType(downtime.id(), workOrderId, "linked");
            if (demoted != 1) {
                throw new IllegalStateException("原 primary 停机关联降级失败: work_order_id=" + workOrderId);
            }
            List<Long> candidates = downtimeRepository.findActiveLinkedWorkOrderIds(
                    downtime.id(), workOrderId);
            if (candidates.isEmpty()) {
                throw new IllegalStateException("停机仍有活跃工单但缺少可提升的 linked 工单: downtime_id=" + downtime.id());
            }
            int promoted = downtimeRepository.updateRelationType(
                    downtime.id(), candidates.getFirst(), "primary");
            if (promoted != 1) {
                throw new IllegalStateException(
                        "最早活跃 linked 工单提升 primary 失败: work_order_id=" + candidates.getFirst());
            }
            result = DOWNTIME_RESULT_PRIMARY_REASSIGNED;
        }
        String equipmentStatus = EquipmentStatusRules.recalculate(
                catalogRepository, downtimeRepository, equipmentId,
                currentEquipmentStatus, workOrderId, now);
        return new DowntimeOutcome(result, equipmentStatus);
    }

    private String parseCancelRequest(String rawBody) {
        CancelRequest request = StrictJson.bind(rawBody, CancelRequest.class);
        String reason = request.reason();
        if (reason.isBlank()) {
            throw ApiException.badRequest("reason 必填");
        }
        if (reason.codePointCount(0, reason.length()) > MAX_REASON_CODE_POINTS) {
            throw ApiException.badRequest("reason 超过最大长度");
        }
        return reason;
    }

    private static InvalidTransitionException invalidTransition(long workOrderId, String currentStatus) {
        return new InvalidTransitionException(
                workOrderId, currentStatus, ACTION_CANCEL, EXPECTED_CANCEL_STATES,
                "工单当前状态不允许取消");
    }

    private record DowntimeOutcome(String result, String equipmentStatus) {
    }

    public record CancelResult(
            long workOrderId,
            String orderNo,
            String status,
            String cancelReason,
            Instant updatedAt,
            List<Long> releasedReservationIds,
            List<CancelPendingReturn> pendingReturns) {
    }
}
