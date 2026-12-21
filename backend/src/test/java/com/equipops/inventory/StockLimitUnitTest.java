package com.equipops.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.shared.web.ApiException;
import com.equipops.testsupport.InMemoryInventoryRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

class StockLimitUnitTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final BigDecimal MAX = StockLimits.MAX_CUMULATIVE_QUANTITY;
    private static final long ORDER_ID = 500L;
    private static final long TECHNICIAN_ID = 2L;

    private InMemoryInventoryRepository inventory;
    private InMemoryWorkOrderRepository workOrders;
    private RecordingAuditRecorder audit;
    private InventoryService service;
    private InventoryActor storekeeper;
    private InventoryActor technician;

    @BeforeEach
    void setUp() {
        inventory = new InMemoryInventoryRepository();
        workOrders = new InMemoryWorkOrderRepository();
        audit = new RecordingAuditRecorder();
        service = new InventoryService(inventory, workOrders, audit,
                new MutableClock(T0, ZoneOffset.UTC));
        storekeeper = new InventoryActor(4L, "storekeeper", null);
        technician = new InventoryActor(TECHNICIAN_ID, "technician", "workshop_1");
        workOrders.seedExistingOrder(new WorkOrderRecord(
                ORDER_ID, "WO-20261217-0500", 100L, "air_compressor", "A",
                "manual_report", "overheat", null, "urgent", "accepted",
                "上限测试工单", "种子", false, 3L, T0));
        workOrders.seedActionState(ORDER_ID, TECHNICIAN_ID, 7L, T0, T0, T0);
    }

    @Test
    void receiveAtCumulativeBoundarySucceedsAndOverflowHasNoPartialWrite() {
        BigDecimal nearMax = MAX.subtract(new BigDecimal("0.01"));
        long partId = inventory.addSparePart("SP-MAX-R", "入库上限件", null, "个", "备件库",
                nearMax, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "CNY", BigDecimal.ONE, T0, T0);
        inventory.insertStockMovement(partId, null, null, "receive", nearMax, 4L, "期初库存", T0);

        service.receive(partId, "{\"quantity\":\"0.01\"}", storekeeper, "127.0.0.1");
        assertThat(inventory.findSparePartById(partId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo(MAX);
        long movementsAfterSuccess = inventory.countMovementsByPartId(partId);
        int auditsAfterSuccess = audit.entries().size();

        ApiException error = assertApi(() ->
                service.receive(partId, "{\"quantity\":\"0.01\"}", storekeeper, "127.0.0.1"));
        assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("STOCK_LIMIT_EXCEEDED");
        assertThat(error.getMessage()).isEqualTo("库存累计数量超出上限");
        SparePartRecord part = inventory.findSparePartById(partId).orElseThrow();
        assertThat(part.onHandQuantity()).isEqualByComparingTo(MAX);
        assertThat(inventory.countMovementsByPartId(partId)).isEqualTo(movementsAfterSuccess);
        assertThat(audit.entries()).hasSize(auditsAfterSuccess);
    }

    @Test
    void returnAtCumulativeBoundarySucceedsAndOverflowHasNoPartialWrite() {
        BigDecimal nearMax = MAX.subtract(new BigDecimal("0.01"));
        long successPart = seedIssuedPart("SP-MAX-T1", nearMax, new BigDecimal("0.01"), null);
        long successReservation = seedIssuedReservation(successPart, new BigDecimal("0.01"));
        service.returnStock(successReservation, "{\"quantity\":\"0.01\"}", storekeeper, "127.0.0.1");
        SparePartRecord after = inventory.findSparePartById(successPart).orElseThrow();
        assertThat(after.onHandQuantity()).isEqualByComparingTo(MAX);
        assertThat(after.returnedQuantity()).isEqualByComparingTo("0.01");
        assertThat(inventory.findReservationById(successReservation).orElseThrow().status())
                .isEqualTo("returned");

        long overflowPart = inventory.addSparePart("SP-MAX-T2", "退库上限件", null, "个", "备件库",
                MAX, BigDecimal.ZERO, new BigDecimal("0.01"), BigDecimal.ZERO,
                BigDecimal.ZERO, "CNY", BigDecimal.ONE, T0, T0);
        long overflowReservation = seedIssuedReservation(overflowPart, new BigDecimal("0.01"));
        long movementsBefore = inventory.countMovementsByPartId(overflowPart);
        int auditsBefore = audit.entries().size();
        ApiException error = assertApi(() ->
                service.returnStock(overflowReservation, "{\"quantity\":\"0.01\"}",
                        storekeeper, "127.0.0.1"));
        assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("STOCK_LIMIT_EXCEEDED");
        assertThat(inventory.findSparePartById(overflowPart).orElseThrow().onHandQuantity())
                .isEqualByComparingTo(MAX);
        assertThat(inventory.findSparePartById(overflowPart).orElseThrow().returnedQuantity())
                .isEqualByComparingTo("0.00");
        ReservationRecord reservation =
                inventory.findReservationById(overflowReservation).orElseThrow();
        assertThat(reservation.status()).isEqualTo("issued");
        assertThat(reservation.returnedQuantity()).isEqualByComparingTo("0.00");
        assertThat(inventory.countMovementsByPartId(overflowPart)).isEqualTo(movementsBefore);
        assertThat(audit.entries()).hasSize(auditsBefore);
    }

    @Test
    void returnAtValidDecimalMaximumRejectsCumulativeOverflowWithoutPartialWrite() {
        long partId = inventory.addSparePart("SP-MAX-RT", "退库累计件", null, "个", "备件库",
                MAX, BigDecimal.ZERO, MAX, BigDecimal.ZERO, BigDecimal.ZERO,
                "CNY", BigDecimal.ONE, T0, T0);
        long reservationId = seedIssuedReservation(partId, new BigDecimal("0.01"));

        ApiException error = assertApi(() ->
                service.returnStock(reservationId, "{\"quantity\":\"0.01\"}",
                        storekeeper, "127.0.0.1"));
        assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("STOCK_LIMIT_EXCEEDED");
        assertThat(inventory.findSparePartById(partId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo(MAX);
        assertThat(inventory.findSparePartById(partId).orElseThrow().returnedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(inventory.findReservationById(reservationId).orElseThrow().returnedQuantity())
                .isEqualByComparingTo("0.00");
    }

    @Test
    void reserveCheckedAgainstCumulativeReservedQuantity() {
        long partId = inventory.addSparePart("SP-MAX-RV", "预占上限件", null, "个", "备件库",
                MAX, MAX, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "CNY", BigDecimal.ONE, T0, T0);

        ApiException error = assertApi(() -> service.reserve(ORDER_ID,
                "{\"part_id\":" + partId + ",\"quantity\":\"0.01\"}",
                technician, "127.0.0.1"));
        assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("STOCK_LIMIT_EXCEEDED");
        assertThat(inventory.findSparePartById(partId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo(MAX);
        assertThat(inventory.allReservations()).isEmpty();
        assertThat(audit.entries()).isEmpty();
    }

    @Test
    void reserveInsufficientStockStillReturnsInsufficientStock() {
        long partId = inventory.addSparePart("SP-LOW-RV", "库存不足件", null, "个", "备件库",
                new BigDecimal("1.00"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, "CNY", BigDecimal.ONE, T0, T0);

        ApiException error = assertApi(() -> service.reserve(ORDER_ID,
                "{\"part_id\":" + partId + ",\"quantity\":\"2.00\"}",
                technician, "127.0.0.1"));
        assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(inventory.findSparePartById(partId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(inventory.allReservations()).isEmpty();
        assertThat(audit.entries()).isEmpty();
    }

    @Test
    void issueCheckedAgainstCumulativeIssuedQuantity() {
        BigDecimal issued = MAX.subtract(new BigDecimal("0.01"));
        long partId = inventory.addSparePart("SP-MAX-IS", "发料上限件", null, "个", "备件库",
                MAX, new BigDecimal("0.02"), issued, BigDecimal.ZERO, BigDecimal.ZERO,
                "CNY", BigDecimal.ONE, T0, T0);
        long reservationId = seedActiveReservation(partId, new BigDecimal("0.02"));
        int auditsBefore = audit.entries().size();

        ApiException error = assertApi(() -> service.issue(reservationId,
                "{\"quantity\":\"0.02\"}", storekeeper, "127.0.0.1"));
        assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("STOCK_LIMIT_EXCEEDED");
        SparePartRecord part = inventory.findSparePartById(partId).orElseThrow();
        assertThat(part.onHandQuantity()).isEqualByComparingTo(MAX);
        assertThat(part.reservedQuantity()).isEqualByComparingTo("0.02");
        assertThat(part.issuedQuantity()).isEqualByComparingTo(issued);
        ReservationRecord reservation = inventory.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo("active");
        assertThat(reservation.issuedQuantity()).isEqualByComparingTo("0.00");
        assertThat(inventory.allMovements()).isEmpty();
        assertThat(audit.entries()).hasSize(auditsBefore);
    }

    private long seedIssuedPart(String code, BigDecimal onHand, BigDecimal issued,
                                BigDecimal returned) {
        BigDecimal received = onHand.add(issued)
                .subtract(returned == null ? BigDecimal.ZERO : returned);
        long partId = inventory.addSparePart(code, code, null, "个", "备件库",
                onHand, BigDecimal.ZERO, issued, returned == null ? BigDecimal.ZERO : returned,
                BigDecimal.ZERO, "CNY", BigDecimal.ONE, T0, T0);
        inventory.insertStockMovement(partId, null, null, "receive", received, 4L, "期初", T0);
        inventory.insertStockMovement(partId, ORDER_ID, null, "issue", issued, 4L, null, T0);
        if (returned != null && returned.signum() > 0) {
            inventory.insertStockMovement(partId, ORDER_ID, null, "return", returned, 4L, null, T0);
        }
        return partId;
    }

    private long seedIssuedReservation(long partId, BigDecimal quantity) {
        long reservationId = inventory.insertReservation(
                ORDER_ID, partId, quantity, TECHNICIAN_ID, T0, T0);
        inventory.setReservationProgress(reservationId, quantity, BigDecimal.ZERO,
                BigDecimal.ZERO, "issued", T0);
        return reservationId;
    }

    private long seedActiveReservation(long partId, BigDecimal quantity) {
        return inventory.insertReservation(ORDER_ID, partId, quantity, TECHNICIAN_ID, T0, T0);
    }

    private static ApiException assertApi(Runnable action) {
        Throwable thrown = catchThrowable(action::run);
        assertThat(thrown).isInstanceOf(ApiException.class);
        return (ApiException) thrown;
    }
}
