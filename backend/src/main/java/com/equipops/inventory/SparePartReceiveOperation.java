package com.equipops.inventory;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.web.ApiException;

/**
 * Shared in-transaction receive logic used by the HTTP receive path and the
 * opening-stock seeder: spare-part row lock, upper-bound check, on_hand
 * increment, receive movement, invariant check and spare_part.received audit.
 */
public final class SparePartReceiveOperation {

    public static final String MOVEMENT_RECEIVE = "receive";
    public static final String AUDIT_RECEIVED = "spare_part.received";
    public static final BigDecimal MAX_QUANTITY = StockLimits.MAX_QUANTITY;

    private final InventoryRepository inventoryRepository;
    private final AuditRecorder auditRecorder;

    public SparePartReceiveOperation(InventoryRepository inventoryRepository, AuditRecorder auditRecorder) {
        this.inventoryRepository = inventoryRepository;
        this.auditRecorder = auditRecorder;
    }

    public ReceiveOutcome receive(long partId, BigDecimal quantity, String note,
                                  long operatorId, String operatorRole,
                                  String traceId, String ip, Instant now) {
        SparePartRecord locked = inventoryRepository.lockSparePartById(partId)
                .orElseThrow(() -> ApiException.notFound("备件不存在"));
        return receiveLocked(locked, quantity, note, operatorId, operatorRole, traceId, ip, now);
    }

    public ReceiveOutcome receive(long partId, BigDecimal quantity, String note,
                                  long operatorId, String operatorRole,
                                  String traceId, String ip, Clock clock) {
        SparePartRecord locked = inventoryRepository.lockSparePartById(partId)
                .orElseThrow(() -> ApiException.notFound("备件不存在"));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        return receiveLocked(locked, quantity, note, operatorId, operatorRole, traceId, ip, now);
    }

    public ReceiveOutcome receiveLocked(SparePartRecord locked, BigDecimal quantity, String note,
                                        long operatorId, String operatorRole,
                                        String traceId, String ip, Instant now) {
        BigDecimal targetOnHand = locked.onHandQuantity().add(quantity);
        StockLimits.requireWithinCumulativeLimit(targetOnHand);
        int updated = inventoryRepository.incrementOnHand(locked.id(), quantity, now);
        if (updated != 1) {
            throw new IllegalStateException("Locked spare part row was not updated");
        }
        long movementId = inventoryRepository.insertStockMovement(
                locked.id(), null, null, MOVEMENT_RECEIVE, quantity, operatorId, note, now);
        SparePartRecord after = inventoryRepository.findSparePartById(locked.id())
                .orElseThrow(() -> new IllegalStateException("Spare part disappeared after update"));

        StockInvariantValidator.validate(inventoryRepository, locked.id());

        Map<String, Object> beforeAudit = StockAuditFields.of(locked);
        Map<String, Object> afterAudit = StockAuditFields.of(after);
        afterAudit.put("part_id", locked.id());
        afterAudit.put("quantity", quantity);
        afterAudit.put("note", note);
        afterAudit.put("movement_id", movementId);
        auditRecorder.record(new AuditEntry(
                operatorId, operatorRole, AUDIT_RECEIVED, "spare_part", locked.id(),
                beforeAudit, afterAudit, traceId, ip, now));

        StockMovementRecord movement = new StockMovementRecord(
                movementId, locked.id(), null, null, MOVEMENT_RECEIVE,
                quantity, operatorId, note, now);
        return new ReceiveOutcome(locked, after, movement);
    }

    public record ReceiveOutcome(SparePartRecord before, SparePartRecord after,
                                 StockMovementRecord movement) {
    }
}
