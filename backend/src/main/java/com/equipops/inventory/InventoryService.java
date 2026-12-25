package com.equipops.inventory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.inventory.InventoryRepository.PendingReturnRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.inventory.InventoryRepository.WorkOrderScopeRecord;
import com.equipops.inventory.SparePartReceiveOperation.ReceiveOutcome;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.idempotency.TransactionLockRetry;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.WorkOrderAccessPolicy;
import com.equipops.shared.security.WorkOrderScope;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.StrictRequestBody;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;

/**
 * Spare part catalog reads, receive/replenishment and reservation creation.
 * Receive locks only the spare-part row; reservations lock work_order first
 * then spare_part and rely on conditional stock updates as the second guard.
 */
@Service
public class InventoryService {

    public static final String ACTION_RECEIVE = "receive";
    public static final String ACTION_RESERVE = "reserve";
    public static final String EXPECTED_RESERVATION_STATES = "accepted/in_progress/paused/returned";
    public static final String STATUS_ACTIVE = "active";
    public static final String MOVEMENT_RECEIVE = "receive";
    private static final Set<String> RESERVABLE_STATUSES = Set.of(
            "accepted", "in_progress", "paused", "returned");
    private static final Set<String> PAGE_ROLES = Set.of("technician", "supervisor", "storekeeper");
    private static final Set<String> MOVEMENT_ROLES = Set.of("supervisor", "storekeeper");
    private static final Set<String> RESERVATION_VIEW_ROLES = Set.of(
            "operator", "technician", "supervisor", "storekeeper");
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_NOTE_CODE_POINTS = 255;
    private static final BigDecimal MAX_QUANTITY = SparePartReceiveOperation.MAX_QUANTITY;
    private static final BigDecimal ZERO_QUANTITY = new BigDecimal("0.00");

    private final InventoryRepository inventoryRepository;
    private final WorkOrderRepository workOrderRepository;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final SparePartReceiveOperation receiveOperation;
    private final ReservationStockOperation reservationStockOperation;

    public InventoryService(InventoryRepository inventoryRepository,
                            WorkOrderRepository workOrderRepository,
                            AuditRecorder auditRecorder,
                            Clock clock) {
        this.inventoryRepository = inventoryRepository;
        this.workOrderRepository = workOrderRepository;
        this.auditRecorder = auditRecorder;
        this.clock = clock;
        this.receiveOperation = new SparePartReceiveOperation(inventoryRepository, auditRecorder);
        this.reservationStockOperation = new ReservationStockOperation(
                inventoryRepository, workOrderRepository, auditRecorder);
    }

    public SparePartPage listSpareParts(InventoryActor actor, int page, int size) {
        requireRole(actor, PAGE_ROLES);
        validatePage(page, size);
        List<SparePartRecord> items = inventoryRepository.findSpareParts(page, size);
        long total = inventoryRepository.countSpareParts();
        return new SparePartPage(items, page, size, total);
    }

    public PendingReturnPage listPendingReturns(InventoryActor actor, int page, int size) {
        requireRole(actor, Set.of("storekeeper", "supervisor"));
        validatePage(page, size);
        List<PendingReturnRecord> items = inventoryRepository.findPendingReturns(page, size);
        long total = inventoryRepository.countPendingReturns();
        return new PendingReturnPage(items, page, size, total);
    }

    public StockMovementPage listMovements(long partId, InventoryActor actor, int page, int size) {
        requireRole(actor, MOVEMENT_ROLES);
        if (partId < 1) {
            throw ApiException.badRequest("备件 ID 不合法");
        }
        validatePage(page, size);
        inventoryRepository.findSparePartById(partId)
                .orElseThrow(() -> ApiException.notFound("备件不存在"));
        List<StockMovementRecord> items = inventoryRepository.findMovementsByPartId(partId, page, size);
        long total = inventoryRepository.countMovementsByPartId(partId);
        return new StockMovementPage(items, page, size, total);
    }

    public ReceiveResult receive(long partId, String rawBody, InventoryActor actor, String ip) {
        requireRole(actor, Set.of("storekeeper"));
        if (partId < 1) {
            throw ApiException.badRequest("备件 ID 不合法");
        }
        ReceiveCommand command = parseReceiveRequest(rawBody);
        ReceiveOutcome outcome = receiveOperation.receive(
                partId, command.quantity(), command.note(),
                actor.userId(), actor.role(), TraceIdFilter.currentTraceId(), ip, clock);
        return new ReceiveResult(outcome.after(), outcome.movement());
    }

    public ReserveResult reserve(long workOrderId, String rawBody, InventoryActor actor, String ip) {
        requireRole(actor, Set.of("technician"));
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        ReservationCommand command = parseReservationRequest(rawBody);

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireAssignedTechnician(actor, state);
        if (!RESERVABLE_STATUSES.contains(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_RESERVE, EXPECTED_RESERVATION_STATES,
                    "工单当前状态不允许预占");
        }
        SparePartRecord before = inventoryRepository.lockSparePartById(command.partId())
                .orElseThrow(() -> ApiException.notFound("备件不存在"));
        StockLimits.requireWithinCumulativeLimit(before.reservedQuantity().add(command.quantity()));
        if (before.availableQuantity().compareTo(command.quantity()) < 0) {
            throw insufficientStock();
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        int updated = inventoryRepository.reserveQuantity(command.partId(), command.quantity(), now);
        if (updated != 1) {
            throw insufficientStock();
        }
        long reservationId = inventoryRepository.insertReservation(
                workOrderId, command.partId(), command.quantity(), actor.userId(), now, now);
        SparePartRecord after = inventoryRepository.findSparePartById(command.partId())
                .orElseThrow(() -> new IllegalStateException("Spare part disappeared after reservation"));

        StockInvariantValidator.validate(inventoryRepository, command.partId());

        Map<String, Object> beforeAudit = StockAuditFields.of(before);
        Map<String, Object> afterAudit = StockAuditFields.of(after);
        afterAudit.put("part_id", command.partId());
        afterAudit.put("reservation_id", reservationId);
        afterAudit.put("quantity", command.quantity());
        afterAudit.put("reservation_status", STATUS_ACTIVE);
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "spare_part.reserved", "work_order", workOrderId,
                beforeAudit, afterAudit, TraceIdFilter.currentTraceId(), ip, now));

        ReservationRecord reservation = new ReservationRecord(
                reservationId, workOrderId, command.partId(),
                before.partCode(), before.name(), before.unit(),
                command.quantity(), ZERO_QUANTITY, ZERO_QUANTITY, ZERO_QUANTITY,
                STATUS_ACTIVE, actor.userId(), now, now,
                before.unitPrice(), before.currency());
        return new ReserveResult(reservation);
    }

    public ReservationMutationResult issue(long reservationId, String rawBody,
                                           InventoryActor actor, String ip) {
        return issue(reservationId, rawBody, actor, ip, new ReservationSnapshotHolder());
    }

    public ReservationMutationResult issue(long reservationId, String rawBody,
                                           InventoryActor actor, String ip,
                                           ReservationSnapshotHolder snapshotHolder) {
        requireRole(actor, Set.of("storekeeper"));
        if (reservationId < 1) {
            throw ApiException.badRequest("预占 ID 不合法");
        }
        BigDecimal quantity = parseQuantityRequest(rawBody);
        ReservationStockOperation.MutationOutcome outcome = reservationStockOperation.issue(
                reservationId, quantity, actor.userId(), actor.role(),
                TraceIdFilter.currentTraceId(), ip, clock, snapshotHolder);
        return ReservationMutationResult.from(outcome);
    }

    public ReservationMutationResult returnStock(long reservationId, String rawBody,
                                                 InventoryActor actor, String ip) {
        return returnStock(reservationId, rawBody, actor, ip, new ReservationSnapshotHolder());
    }

    public ReservationMutationResult returnStock(long reservationId, String rawBody,
                                                 InventoryActor actor, String ip,
                                                 ReservationSnapshotHolder snapshotHolder) {
        requireRole(actor, Set.of("storekeeper"));
        if (reservationId < 1) {
            throw ApiException.badRequest("预占 ID 不合法");
        }
        BigDecimal quantity = parseQuantityRequest(rawBody);
        ReservationStockOperation.MutationOutcome outcome = reservationStockOperation.returnStock(
                reservationId, quantity, actor.userId(), actor.role(),
                TraceIdFilter.currentTraceId(), ip, clock, snapshotHolder);
        return ReservationMutationResult.from(outcome);
    }

    public ReservationMutationResult release(long reservationId, InventoryActor actor, String ip) {
        return release(reservationId, actor, ip, new ReservationSnapshotHolder());
    }

    public ReservationMutationResult release(long reservationId, InventoryActor actor, String ip,
                                             ReservationSnapshotHolder snapshotHolder) {
        requireRole(actor, Set.of("supervisor"));
        if (reservationId < 1) {
            throw ApiException.badRequest("预占 ID 不合法");
        }
        ReservationStockOperation.MutationOutcome outcome = reservationStockOperation.release(
                reservationId, actor.userId(), actor.role(),
                TraceIdFilter.currentTraceId(), ip, clock, snapshotHolder);
        return ReservationMutationResult.from(outcome);
    }

    public void validateReceiveRequest(long partId, String rawBody) {
        if (partId < 1) {
            throw ApiException.badRequest("备件 ID 不合法");
        }
        parseReceiveRequest(rawBody);
    }

    public void validateReservationRequest(long workOrderId, String rawBody) {
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        parseReservationRequest(rawBody);
    }

    public void validateQuantityRequest(long reservationId, String rawBody) {
        if (reservationId < 1) {
            throw ApiException.badRequest("预占 ID 不合法");
        }
        parseQuantityRequest(rawBody);
    }

    /**
     * Fixes the first unlocked reservation snapshot for a single logical
     * issue/return/release command after static validation and before the
     * possibly blocking idempotency claim. Replaying a completed key still
     * short-circuits in the idempotency executor; the locked path remains the
     * authoritative progress check and always compares against this snapshot.
     */
    public void captureReservationSnapshot(long reservationId, ReservationSnapshotHolder snapshotHolder) {
        if (reservationId < 1) {
            throw ApiException.badRequest("预占 ID 不合法");
        }
        if (snapshotHolder == null) {
            throw new IllegalArgumentException("snapshotHolder is required");
        }
        if (snapshotHolder.isCaptured()) {
            return;
        }
        int retries = 0;
        while (true) {
            try {
                ReservationRecord snapshot = inventoryRepository.findReservationById(reservationId)
                        .orElse(null);
                if (snapshot == null) {
                    snapshotHolder.captureMissing();
                } else {
                    snapshotHolder.capture(snapshot);
                }
                return;
            } catch (RuntimeException exception) {
                if (!TransactionLockRetry.isRetryableLockFailure(exception)) {
                    throw exception;
                }
                if (retries < TransactionLockRetry.MAX_LOCK_RETRIES) {
                    retries++;
                    continue;
                }
                throw TransactionLockRetry.concurrentConflict();
            }
        }
    }

    public void validateReleaseRequest(long reservationId, String rawBody) {
        if (reservationId < 1) {
            throw ApiException.badRequest("预占 ID 不合法");
        }
        StrictRequestBody.requireEmpty(rawBody);
    }

    /**
     * Lock phase for cancellation: the caller already holds the equipment and
     * work_order row locks; this method locks spare_part rows by id ascending
     * and then reservation rows by id ascending, returning the locked rows for
     * the execution phase after the caller has taken its operation time.
     */
    public CancelClosurePlan prepareCancelClosure(long workOrderId) {
        List<ReservationRecord> candidates = inventoryRepository.findReservationsByWorkOrderId(workOrderId);
        List<Long> partIds = candidates.stream()
                .filter(reservation -> isOpenReservationStatus(reservation.status()))
                .map(ReservationRecord::partId)
                .distinct()
                .sorted()
                .toList();
        Map<Long, SparePartRecord> lockedParts = new LinkedHashMap<>();
        for (Long partId : partIds) {
            SparePartRecord part = inventoryRepository.lockSparePartById(partId)
                    .orElseThrow(() -> ApiException.notFound("备件不存在"));
            lockedParts.put(partId, part);
        }
        List<ReservationRecord> locked = inventoryRepository.lockReservationsByWorkOrderId(workOrderId);
        return new CancelClosurePlan(lockedParts, locked);
    }

    /**
     * Execution phase for cancellation: releases remaining unissued quantities
     * only. Already-issued quantities stay on the reservation and are reported
     * as pending return tasks for the storekeeper; stock is not returned here.
     */
    public CancelClosureResult executeCancelClosure(
            CancelClosurePlan plan, long operatorId, String operatorRole,
            String traceId, String ip, Instant now) {
        Map<Long, SparePartRecord> lockedParts = new LinkedHashMap<>(plan.lockedParts());
        List<ReservationRecord> locked = plan.lockedReservations();
        List<Long> releasedIds = new ArrayList<>();
        List<CancelPendingReturn> pendingReturns = new ArrayList<>();
        for (ReservationRecord reservation : locked) {
            if (!isOpenReservationStatus(reservation.status())) {
                continue;
            }
            SparePartRecord part = lockedParts.get(reservation.partId());
            if (part == null) {
                throw new IllegalStateException("取消闭包遇到未预锁备件: part_id=" + reservation.partId()
                        + ", reservation_id=" + reservation.id());
            }
            BigDecimal remaining = ReservationStockOperation.remaining(reservation);
            if (("active".equals(reservation.status())
                    || "partially_issued".equals(reservation.status()))
                    && remaining.signum() > 0) {
                ReservationStockOperation.MutationOutcome outcome = reservationStockOperation.releaseLocked(
                        reservation, part, operatorId, operatorRole, traceId, ip, now);
                releasedIds.add(reservation.id());
                reservation = outcome.reservation();
                part = outcome.sparePart();
            }
            lockedParts.put(part.id(), part);
            if ("active".equals(reservation.status()) || "partially_issued".equals(reservation.status())) {
                throw new IllegalStateException("取消工单后仍存在活跃预占: " + reservation.id());
            }
            if (reservation.quantity().compareTo(
                    reservation.issuedQuantity().add(reservation.releasedQuantity())) != 0) {
                throw new IllegalStateException("取消工单后预占仍有剩余: " + reservation.id());
            }
            BigDecimal unreturned = reservation.issuedQuantity().subtract(reservation.returnedQuantity());
            if (unreturned.signum() > 0) {
                pendingReturns.add(new CancelPendingReturn(
                        reservation.id(), reservation.partId(), reservation.partCode(),
                        reservation.name(), reservation.unit(), unreturned));
            }
        }
        return new CancelClosureResult(List.copyOf(releasedIds), List.copyOf(pendingReturns));
    }

    public ReservationView reservationView(long workOrderId, InventoryActor actor) {
        requireRole(actor, RESERVATION_VIEW_ROLES);
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        WorkOrderScopeRecord record = inventoryRepository.findWorkOrderScope(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        Role role = Role.fromClaim(actor.role()).orElseThrow(() -> ApiException.forbidden("无权限执行该操作"));
        WorkOrderScope scope = WorkOrderAccessPolicy.scopeFor(role, actor.userId(), actor.workshop());
        boolean storekeeper = scope.kind() == WorkOrderScope.Kind.SPARE_PART_LINKED;
        if (!storekeeper && !WorkOrderAccessPolicy.canView(
                scope, record.workshop(), record.reporterId(), record.assignedTo(), false)) {
            throw ApiException.outOfScope("工单不存在");
        }
        List<ReservationRecord> reservations = inventoryRepository.findReservationsByWorkOrderId(workOrderId);
        List<StockMovementRecord> movements = inventoryRepository.findMovementsByWorkOrderId(workOrderId);
        if (storekeeper && !WorkOrderAccessPolicy.canView(
                scope, record.workshop(), record.reporterId(), record.assignedTo(),
                !reservations.isEmpty() || !movements.isEmpty())) {
            throw ApiException.outOfScope("工单不存在");
        }
        return new ReservationView(reservations, movements);
    }

    private static boolean isOpenReservationStatus(String status) {
        return "active".equals(status)
                || "partially_issued".equals(status)
                || "issued".equals(status)
                || "released".equals(status);
    }

    private ReceiveCommand parseReceiveRequest(String rawBody) {
        ReceiveRequest request = StrictJson.bind(rawBody, ReceiveRequest.class);
        BigDecimal quantity = normalizeQuantity(request.quantity(), "quantity");
        String note = request.note();
        if (note != null && note.codePointCount(0, note.length()) > MAX_NOTE_CODE_POINTS) {
            throw ApiException.badRequest("note 超过最大长度");
        }
        return new ReceiveCommand(quantity, note);
    }

    private ReservationCommand parseReservationRequest(String rawBody) {
        ReservationCreateRequest request = StrictJson.bind(rawBody, ReservationCreateRequest.class);
        long partId = request.part_id();
        if (partId < 1) {
            throw ApiException.badRequest("part_id 不合法");
        }
        BigDecimal quantity = normalizeQuantity(request.quantity(), "quantity");
        return new ReservationCommand(partId, quantity);
    }

    private BigDecimal parseQuantityRequest(String rawBody) {
        QuantityRequest request = StrictJson.bind(rawBody, QuantityRequest.class);
        return normalizeQuantity(request.quantity(), "quantity");
    }

    private static BigDecimal normalizeQuantity(BigDecimal value, String fieldName) {
        if (value == null) {
            throw ApiException.badRequest(fieldName + " 必须为十进制字符串");
        }
        if (value.signum() <= 0) {
            throw ApiException.badRequest(fieldName + " 必须大于 0");
        }
        if (value.compareTo(MAX_QUANTITY) > 0) {
            throw ApiException.badRequest(fieldName + " 超出范围");
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw ApiException.badRequest(fieldName + " 最多两位小数");
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static void requireRole(InventoryActor actor, Set<String> roles) {
        if (actor == null || !roles.contains(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
    }

    private static void requireAssignedTechnician(InventoryActor actor, WorkOrderActionState state) {
        if (!WorkOrderAccessPolicy.isAssignedTo(actor.userId(), state.assignedTo())) {
            throw ApiException.outOfScope("工单不存在");
        }
    }

    private static void validatePage(int page, int size) {
        if (page < 1 || size < 1 || size > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("分页参数不合法");
        }
    }

    private static ApiException insufficientStock() {
        return new ApiException(HttpStatus.CONFLICT, "INSUFFICIENT_STOCK",
                "备件可用量不足", Map.of(), null);
    }

    public record SparePartPage(List<SparePartRecord> items, int page, int size, long total) {
    }

    public record StockMovementPage(List<StockMovementRecord> items, int page, int size, long total) {
    }

    public record PendingReturnPage(List<PendingReturnRecord> items, int page, int size, long total) {
    }

    public record ReceiveResult(SparePartRecord sparePart, StockMovementRecord movement) {
    }

    public record ReserveResult(ReservationRecord reservation) {
    }

    public record ReservationView(List<ReservationRecord> reservations,
                                  List<StockMovementRecord> movements) {
    }

    public record CancelClosurePlan(Map<Long, SparePartRecord> lockedParts,
                                    List<ReservationRecord> lockedReservations) {
    }

    public record CancelClosureResult(List<Long> releasedReservationIds,
                                      List<CancelPendingReturn> pendingReturns) {
    }

    public record CancelPendingReturn(long reservationId, long partId, String partCode,
                                      String partName, String unit, BigDecimal quantity) {
    }

    public record ReservationMutationResult(ReservationRecord reservation, SparePartRecord sparePart,
                                            StockMovementRecord movement) {
        static ReservationMutationResult from(ReservationStockOperation.MutationOutcome outcome) {
            return new ReservationMutationResult(
                    outcome.reservation(), outcome.sparePart(), outcome.movement());
        }
    }

    private record ReceiveCommand(BigDecimal quantity, String note) {
    }

    private record ReservationCommand(long partId, BigDecimal quantity) {
    }
}
