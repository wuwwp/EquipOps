package com.equipops.workorder.mapper;

import java.time.Instant;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderLifecycleState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

@Mapper
public interface WorkOrderMapper extends BaseMapper<WorkOrderEntity> {

    WorkOrderRecord findOpenByDedupKeyForUpdate(@Param("equipmentId") long equipmentId,
                                                @Param("faultTypeCode") String faultTypeCode);

    WorkOrderRecord selectWorkOrderRecordById(@Param("id") long id);

    WorkOrderActionState findActionStateForUpdate(@Param("id") long id);

    WorkOrderLifecycleState findLifecycleForUpdate(@Param("id") long id);

    int updateDispatched(@Param("workOrderId") long workOrderId,
                         @Param("technicianId") long technicianId,
                         @Param("assignedBy") long assignedBy,
                         @Param("assignedAt") Instant assignedAt,
                         @Param("updatedAt") Instant updatedAt);

    int updateAccepted(@Param("workOrderId") long workOrderId,
                       @Param("technicianId") long technicianId,
                       @Param("acceptedAt") Instant acceptedAt,
                       @Param("updatedAt") Instant updatedAt);

    int updateStarted(@Param("workOrderId") long workOrderId,
                      @Param("fromStatus") String fromStatus,
                      @Param("startRepairAt") Instant startRepairAt,
                      @Param("updatedAt") Instant updatedAt);

    int updatePaused(@Param("workOrderId") long workOrderId,
                     @Param("fromStatus") String fromStatus,
                     @Param("reason") String reason,
                     @Param("note") String note,
                     @Param("pauseStartedAt") Instant pauseStartedAt,
                     @Param("updatedAt") Instant updatedAt);

    int updateResumed(@Param("workOrderId") long workOrderId,
                      @Param("pauseEndedAt") Instant pauseEndedAt,
                      @Param("startRepairAt") Instant startRepairAt,
                      @Param("updatedAt") Instant updatedAt);

    int updateSubmittedForAcceptance(@Param("workOrderId") long workOrderId,
                                     @Param("submitAcceptanceAt") Instant submitAcceptanceAt,
                                     @Param("updatedAt") Instant updatedAt);

    int updateAcceptancePassed(@Param("workOrderId") long workOrderId,
                               @Param("acceptedAcceptanceAt") Instant acceptedAcceptanceAt,
                               @Param("updatedAt") Instant updatedAt);

    int updateAcceptanceRejected(@Param("workOrderId") long workOrderId,
                                 @Param("acceptedAcceptanceAt") Instant acceptedAcceptanceAt,
                                 @Param("updatedAt") Instant updatedAt);

    int updateClosed(@Param("workOrderId") long workOrderId,
                     @Param("closedBy") long closedBy,
                     @Param("closedAt") Instant closedAt,
                     @Param("updatedAt") Instant updatedAt);

    int updateCancelled(@Param("workOrderId") long workOrderId,
                        @Param("fromStatus") String fromStatus,
                        @Param("cancelReason") String cancelReason,
                        @Param("pauseEndedAt") Instant pauseEndedAt,
                        @Param("updatedAt") Instant updatedAt);

    int insertInitialStatusHistory(@Param("workOrderId") long workOrderId,
                                   @Param("toStatus") String toStatus,
                                   @Param("operatorId") Long operatorId,
                                   @Param("enteredAt") Instant enteredAt);

    int closeCurrentStatusHistory(@Param("workOrderId") long workOrderId,
                                  @Param("leftAt") Instant leftAt);

    int insertStatusHistory(@Param("workOrderId") long workOrderId,
                            @Param("fromStatus") String fromStatus,
                            @Param("toStatus") String toStatus,
                            @Param("operatorId") Long operatorId,
                            @Param("enteredAt") Instant enteredAt);

    int insertSequenceRowIfAbsent(@Param("bizDate") String bizDate);

    Integer selectSequenceForUpdate(@Param("bizDate") String bizDate);

    int updateSequence(@Param("bizDate") String bizDate, @Param("lastSeq") int lastSeq);
}