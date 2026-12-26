package com.equipops.inventory;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.equipops.inventory.InventoryRepository.PendingReturnRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.inventory.InventoryRepository.WorkOrderScopeRecord;

@Mapper
public interface InventoryMapper {

    List<PendingReturnRecord> findPendingReturns(@Param("limit") int limit, @Param("offset") long offset);

    long countPendingReturns();

    SparePartRecord findSparePartById(@Param("id") long id);

    SparePartRecord lockSparePartById(@Param("id") long id);

    List<SparePartRecord> findSpareParts(@Param("limit") int limit, @Param("offset") long offset);

    long countSpareParts();

    int incrementOnHand(@Param("partId") long partId, @Param("quantity") BigDecimal quantity,
                        @Param("updatedAt") Instant updatedAt);

    int reserveQuantity(@Param("partId") long partId, @Param("quantity") BigDecimal quantity,
                        @Param("updatedAt") Instant updatedAt);

    int insertStockMovement(Map<String, Object> values);

    int insertReservation(Map<String, Object> values);

    List<StockMovementRecord> findMovementsByPartId(@Param("partId") long partId,
                                                    @Param("limit") int limit,
                                                    @Param("offset") long offset);

    List<StockMovementRecord> findAllMovementsByPartId(@Param("partId") long partId);

    List<StockMovementRecord> findMovementsByNoteForUpdate(@Param("partId") long partId,
                                                           @Param("note") String note);

    long countMovementsByPartId(@Param("partId") long partId);

    List<ReservationRecord> findReservationsByPartId(@Param("partId") long partId);

    List<ReservationRecord> findReservationsByWorkOrderId(@Param("workOrderId") long workOrderId);

    List<ReservationRecord> lockReservationsByWorkOrderId(@Param("workOrderId") long workOrderId);

    List<StockMovementRecord> findMovementsByWorkOrderId(@Param("workOrderId") long workOrderId);

    long findLatestIssueMovementId(@Param("workOrderId") long workOrderId);

    WorkOrderScopeRecord findWorkOrderScope(@Param("workOrderId") long workOrderId);

    ReservationRecord findReservationById(@Param("id") long id);

    ReservationRecord lockReservationById(@Param("id") long id);

    int issueReservation(@Param("reservationId") long reservationId,
                         @Param("quantity") BigDecimal quantity,
                         @Param("updatedAt") Instant updatedAt);

    int issueStock(@Param("partId") long partId, @Param("quantity") BigDecimal quantity,
                   @Param("updatedAt") Instant updatedAt);

    int returnReservation(@Param("reservationId") long reservationId,
                          @Param("quantity") BigDecimal quantity,
                          @Param("releaseRemaining") BigDecimal releaseRemaining,
                          @Param("updatedAt") Instant updatedAt);

    int returnStock(@Param("partId") long partId, @Param("quantity") BigDecimal quantity,
                    @Param("reservedRelease") BigDecimal reservedRelease,
                    @Param("updatedAt") Instant updatedAt);

    int releaseReservation(@Param("reservationId") long reservationId,
                           @Param("remainingQuantity") BigDecimal remainingQuantity,
                           @Param("updatedAt") Instant updatedAt);

    int reduceReserved(@Param("partId") long partId, @Param("quantity") BigDecimal quantity,
                       @Param("updatedAt") Instant updatedAt);

    long countActiveReservations(@Param("workOrderId") long workOrderId);
}