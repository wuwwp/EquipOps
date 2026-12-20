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

import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.inventory.InventoryRepository.WorkOrderScopeRecord;
import com.equipops.inventory.SparePartReceiveOperation.ReceiveOutcome;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.canonical.CanonicalJson;
import com.equipops.shared.canonical.CanonicalizationException;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
    private static final Pattern DECIMAL_PATTERN = Pattern.compile("^-?\\d+(\\.\\d+)?$");
    private static final Set<String> RECEIVE_FIELDS = Set.of("quantity", "note");
    private static final Set<String> RESERVATION_FIELDS = Set.of("part_id", "quantity");
    private static final Set<String> QUANTITY_FIELDS = Set.of("quantity");

    private final InventoryRepository inventoryRepository;
    private final WorkOrderRepository workOrderRepository;
    private final AuditRecorder auditRecorder;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final SparePartReceiveOperation receiveOperation;
    private final ReservationStockOperation reservationStockOperation;

    public InventoryService(InventoryRepository inventoryRepository,
                            WorkOrderRepository workOrderRepository,
                            AuditRecorder auditRecorder,
                            JsonMapper jsonMapper,
                            Clock clock) {
        this.inventoryRepository = inventoryRepository;
        this.workOrderRepository = workOrderRepository;
        this.auditRecorder = auditRecorder;
        this.jsonMapper = jsonMapper;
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
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        ReceiveOutcome outcome = receiveOperation.receive(
                partId, command.quantity(), command.note(),
                actor.userId(), actor.role(), TraceIdFilter.currentTraceId(), ip, now);
        return new ReceiveResult(outcome.after(), outcome.movement());
    }

    public ReserveResult reserve(long workOrderId, String rawBody, InventoryActor actor, String ip) {
        requireRole(actor, Set.of("technician"));
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        ReservationCommand command = parseReservationRequest(rawBody);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (state.assignedTo() == null || !state.assignedTo().equals(actor.userId())) {
            throw ApiException.notFound("工单不存在");
        }
        if (!RESERVABLE_STATUSES.contains(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_RESERVE, EXPECTED_RESERVATION_STATES,
                    "工单当前状态不允许预占");
        }
        SparePartRecord before = inventoryRepository.lockSparePartById(command.partId())
                .orElseThrow(() -> ApiException.notFound("备件不存在"));
        if (before.availableQuantity().compareTo(command.quantity()) < 0) {
            throw insufficientStock();
        }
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
        requireRole(actor, Set.of("storekeeper"));
        if (reservationId < 1) {
            throw ApiException.badRequest("预占 ID 不合法");
        }
        BigDecimal quantity = parseQuantityRequest(rawBody);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        ReservationStockOperation.MutationOutcome outcome = reservationStockOperation.issue(
                reservationId, quantity, actor.userId(), actor.role(),
                TraceIdFilter.currentTraceId(), ip, now);
        return ReservationMutationResult.from(outcome);
    }

    public ReservationMutationResult returnStock(long reservationId, String rawBody,
                                                 InventoryActor actor, String ip) {
        requireRole(actor, Set.of("storekeeper"));
        if (reservationId < 1) {
            throw ApiException.badRequest("预占 ID 不合法");
        }
        BigDecimal quantity = parseQuantityRequest(rawBody);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        ReservationStockOperation.MutationOutcome outcome = reservationStockOperation.returnStock(
                reservationId, quantity, actor.userId(), actor.role(),
                TraceIdFilter.currentTraceId(), ip, now);
        return ReservationMutationResult.from(outcome);
    }

    public ReservationMutationResult release(long reservationId, InventoryActor actor, String ip) {
        requireRole(actor, Set.of("supervisor"));
        if (reservationId < 1) {
            throw ApiException.badRequest("预占 ID 不合法");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        ReservationStockOperation.MutationOutcome outcome = reservationStockOperation.release(
                reservationId, actor.userId(), actor.role(),
                TraceIdFilter.currentTraceId(), ip, now);
        return ReservationMutationResult.from(outcome);
    }

    public void validateReceiveRequest(String rawBody) {
        parseReceiveRequest(rawBody);
    }

    public void validateReservationRequest(String rawBody) {
        parseReservationRequest(rawBody);
    }

    public void validateQuantityRequest(String rawBody) {
        parseQuantityRequest(rawBody);
    }

    /**
     * Closes every open reservation of a work order during cancellation. The
     * caller already holds the equipment and work_order row locks; this method
     * locks spare_part rows by id ascending, then reservation rows by id
     * ascending, releases remaining quantities first and auto-returns every
     * issued-but-unreturned quantity through the shared stock operation.
     */
    public CancelClosureResult closeReservationsForCancelledWorkOrder(
            long workOrderId, long operatorId, String operatorRole,
            String traceId, String ip, Instant now) {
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
        List<Long> releasedIds = new ArrayList<>();
        List<AutoReturned> autoReturned = new ArrayList<>();
        for (ReservationRecord reservation : locked) {
            if (!isOpenReservationStatus(reservation.status())) {
                continue;
            }
            SparePartRecord part = lockedParts.get(reservation.partId());
            if (part == null) {
                part = inventoryRepository.lockSparePartById(reservation.partId())
                        .orElseThrow(() -> ApiException.notFound("备件不存在"));
                lockedParts.put(part.id(), part);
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
            BigDecimal unreturned = reservation.issuedQuantity().subtract(reservation.returnedQuantity());
            if (unreturned.signum() > 0) {
                ReservationStockOperation.MutationOutcome outcome = reservationStockOperation.returnStockLocked(
                        reservation, part, unreturned, operatorId, operatorRole, traceId, ip, now);
                autoReturned.add(new AutoReturned(reservation.id(), unreturned));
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
            if (reservation.issuedQuantity().compareTo(reservation.returnedQuantity()) != 0) {
                throw new IllegalStateException("取消工单后仍有未退发料: " + reservation.id());
            }
        }
        return new CancelClosureResult(List.copyOf(releasedIds), List.copyOf(autoReturned));
    }

    public ReservationView reservationView(long workOrderId, InventoryActor actor) {
        requireRole(actor, RESERVATION_VIEW_ROLES);
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        WorkOrderScopeRecord scope = inventoryRepository.findWorkOrderScope(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        boolean reporter = Long.valueOf(actor.userId()).equals(scope.reporterId());
        switch (actor.role()) {
            case "operator" -> {
                boolean sameWorkshop = scope.workshop() != null && scope.workshop().equals(actor.workshop());
                if (!sameWorkshop && !reporter) {
                    throw ApiException.notFound("工单不存在");
                }
            }
            case "technician" -> {
                boolean assigned = Long.valueOf(actor.userId()).equals(scope.assignedTo());
                if (!assigned && !reporter) {
                    throw ApiException.notFound("工单不存在");
                }
            }
            case "supervisor", "storekeeper" -> {
            }
            default -> throw ApiException.forbidden("无权限执行该操作");
        }
        List<ReservationRecord> reservations = inventoryRepository.findReservationsByWorkOrderId(workOrderId);
        List<StockMovementRecord> movements = inventoryRepository.findMovementsByWorkOrderId(workOrderId);
        if ("storekeeper".equals(actor.role()) && reservations.isEmpty() && movements.isEmpty()) {
            throw ApiException.notFound("工单不存在");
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
        JsonNode root = parseObject(rawBody);
        Set<String> names = fieldNames(root);
        if (!RECEIVE_FIELDS.containsAll(names) || !names.contains("quantity")) {
            throw ApiException.badRequest("请求参数不合法");
        }
        BigDecimal quantity = parseQuantity(root.get("quantity"), "quantity");
        String note = null;
        JsonNode noteNode = root.get("note");
        if (noteNode != null && !noteNode.isNull()) {
            if (!noteNode.isString()) {
                throw ApiException.badRequest("note 必须为字符串");
            }
            note = noteNode.stringValue();
            if (note.codePointCount(0, note.length()) > MAX_NOTE_CODE_POINTS) {
                throw ApiException.badRequest("note 超过最大长度");
            }
        }
        return new ReceiveCommand(quantity, note);
    }

    private ReservationCommand parseReservationRequest(String rawBody) {
        JsonNode root = parseObject(rawBody);
        if (!fieldNames(root).equals(RESERVATION_FIELDS)) {
            throw ApiException.badRequest("请求参数不合法");
        }
        JsonNode partNode = root.get("part_id");
        if (partNode == null || !partNode.isIntegralNumber() || !partNode.canConvertToLong()) {
            throw ApiException.badRequest("part_id 必须为整数");
        }
        long partId = partNode.longValue();
        if (partId < 1) {
            throw ApiException.badRequest("part_id 不合法");
        }
        BigDecimal quantity = parseQuantity(root.get("quantity"), "quantity");
        return new ReservationCommand(partId, quantity);
    }

    private BigDecimal parseQuantityRequest(String rawBody) {
        JsonNode root = parseObject(rawBody);
        if (!fieldNames(root).equals(QUANTITY_FIELDS)) {
            throw ApiException.badRequest("请求参数不合法");
        }
        return parseQuantity(root.get("quantity"), "quantity");
    }

    private static BigDecimal parseQuantity(JsonNode node, String fieldName) {
        if (node == null || !node.isString()) {
            throw ApiException.badRequest(fieldName + " 必须为十进制字符串");
        }
        String text = node.stringValue();
        if (!DECIMAL_PATTERN.matcher(text).matches()) {
            throw ApiException.badRequest(fieldName + " 必须为十进制字符串");
        }
        BigDecimal value;
        try {
            value = new BigDecimal(text);
        } catch (NumberFormatException exception) {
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

    private JsonNode parseObject(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw ApiException.badRequest("请求参数不合法");
        }
        try {
            CanonicalJson.canonicalize(rawBody);
            JsonNode root = jsonMapper.readTree(rawBody);
            if (root == null || !root.isObject()) {
                throw ApiException.badRequest("请求参数不合法");
            }
            return root;
        } catch (CanonicalizationException | JacksonException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }
    }

    private static Set<String> fieldNames(JsonNode root) {
        Set<String> names = new HashSet<>();
        for (String name : root.propertyNames()) {
            names.add(name);
        }
        return names;
    }

    private static void requireRole(InventoryActor actor, Set<String> roles) {
        if (actor == null || !roles.contains(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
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

    public record ReceiveResult(SparePartRecord sparePart, StockMovementRecord movement) {
    }

    public record ReserveResult(ReservationRecord reservation) {
    }

    public record ReservationView(List<ReservationRecord> reservations,
                                  List<StockMovementRecord> movements) {
    }

    public record CancelClosureResult(List<Long> releasedReservationIds,
                                      List<AutoReturned> autoReturned) {
    }

    public record AutoReturned(long reservationId, BigDecimal quantity) {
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
