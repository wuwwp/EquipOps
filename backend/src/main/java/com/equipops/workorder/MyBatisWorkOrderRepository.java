package com.equipops.workorder;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;

import com.equipops.workorder.mapper.WorkOrderEntity;
import com.equipops.workorder.mapper.WorkOrderMapper;

/**
 * MyBatis-Plus implementation of the work-order persistence port. The mapper
 * is resolved lazily so in-memory test contexts that exclude MyBatis-Plus
 * auto-configuration can still create this bean without invoking it.
 */
@Repository
public class MyBatisWorkOrderRepository implements WorkOrderRepository {

    private final WorkOrderMapper mapper;

    public MyBatisWorkOrderRepository(ObjectProvider<WorkOrderMapper> mapperProvider) {
        this.mapper = mapperProvider.getIfAvailable();
    }

    private WorkOrderMapper mapper() {
        if (mapper == null) {
            throw new IllegalStateException("WorkOrderMapper is unavailable in this application context");
        }
        return mapper;
    }

    @Override
    public Optional<WorkOrderRecord> findOpenByDedupKeyForUpdate(long equipmentId, String faultTypeCode) {
        return Optional.ofNullable(mapper().findOpenByDedupKeyForUpdate(equipmentId, faultTypeCode));
    }

    @Override
    public Optional<WorkOrderRecord> findById(long id) {
        return Optional.ofNullable(mapper().selectWorkOrderRecordById(id));
    }

    @Override
    public Optional<WorkOrderActionState> findByIdForUpdate(long id) {
        return Optional.ofNullable(mapper().findActionStateForUpdate(id));
    }

    @Override
    public Optional<WorkOrderLifecycleState> findLifecycleForUpdate(long id) {
        return Optional.ofNullable(mapper().findLifecycleForUpdate(id));
    }

    @Override
    public long insert(NewWorkOrder workOrder) {
        WorkOrderEntity entity = new WorkOrderEntity();
        entity.setOrderNo(workOrder.orderNo());
        entity.setEquipmentId(workOrder.equipmentId());
        entity.setEquipmentType(workOrder.equipmentType());
        entity.setSlaClass(workOrder.slaClass());
        entity.setSourceType(workOrder.sourceType());
        entity.setFaultTypeCode(workOrder.faultTypeCode());
        entity.setSourceFaultCode(workOrder.sourceFaultCode());
        entity.setPriority(workOrder.priority());
        entity.setStatus(workOrder.status());
        entity.setTitle(workOrder.title());
        entity.setDescription(workOrder.description());
        entity.setDowntime(workOrder.isDowntime());
        entity.setReporterId(workOrder.reporterId());
        entity.setDedupKey(workOrder.dedupKey());
        if (workOrder.dueResponseAt() != null) {
            entity.setDueResponseAt(toLocalDateTime(workOrder.dueResponseAt()));
        }
        if (workOrder.dueResolveAt() != null) {
            entity.setDueResolveAt(toLocalDateTime(workOrder.dueResolveAt()));
        }
        entity.setCreatedAt(toLocalDateTime(workOrder.createdAt()));
        entity.setUpdatedAt(toLocalDateTime(workOrder.updatedAt()));
        try {
            mapper().insert(entity);
        } catch (DuplicateKeyException exception) {
            if (isActiveDedupKeyViolation(exception)) {
                throw new DuplicateDedupKeyException(exception);
            }
            throw exception;
        }
        Long key = entity.getId();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain work order id");
        }
        return key;
    }

    @Override
    public int updateDispatched(long workOrderId, long technicianId, long assignedBy,
                                Instant assignedAt, Instant updatedAt) {
        return mapper().updateDispatched(workOrderId, technicianId, assignedBy, assignedAt, updatedAt);
    }

    @Override
    public int updateAccepted(long workOrderId, long technicianId, Instant acceptedAt, Instant updatedAt) {
        return mapper().updateAccepted(workOrderId, technicianId, acceptedAt, updatedAt);
    }

    @Override
    public int updateStarted(long workOrderId, String fromStatus, Instant startRepairAt, Instant updatedAt) {
        return mapper().updateStarted(workOrderId, fromStatus, startRepairAt, updatedAt);
    }

    @Override
    public int updatePaused(long workOrderId, String fromStatus, String reason, String note,
                            Instant pauseStartedAt, Instant updatedAt) {
        return mapper().updatePaused(workOrderId, fromStatus, reason, note, pauseStartedAt, updatedAt);
    }

    @Override
    public int updateResumed(long workOrderId, Instant pauseEndedAt, Instant startRepairAt, Instant updatedAt) {
        return mapper().updateResumed(workOrderId, pauseEndedAt, startRepairAt, updatedAt);
    }

    @Override
    public int updateSubmittedForAcceptance(long workOrderId, Instant submitAcceptanceAt, Instant updatedAt) {
        return mapper().updateSubmittedForAcceptance(workOrderId, submitAcceptanceAt, updatedAt);
    }

    @Override
    public int updateAcceptancePassed(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt) {
        return mapper().updateAcceptancePassed(workOrderId, acceptedAcceptanceAt, updatedAt);
    }

    @Override
    public int updateAcceptanceRejected(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt) {
        return mapper().updateAcceptanceRejected(workOrderId, acceptedAcceptanceAt, updatedAt);
    }

    @Override
    public int updateClosed(long workOrderId, long closedBy, Instant closedAt, Instant updatedAt) {
        return mapper().updateClosed(workOrderId, closedBy, closedAt, updatedAt);
    }

    @Override
    public int updateCancelled(long workOrderId, String fromStatus, String cancelReason,
                               Instant pauseEndedAt, Instant updatedAt) {
        return mapper().updateCancelled(workOrderId, fromStatus, cancelReason, pauseEndedAt, updatedAt);
    }

    @Override
    public void insertInitialStatusHistory(long workOrderId, String toStatus, Long operatorId, Instant enteredAt) {
        mapper().insertInitialStatusHistory(workOrderId, toStatus, operatorId, enteredAt);
    }

    @Override
    public void closeCurrentStatusHistory(long workOrderId, Instant leftAt) {
        int updated = mapper().closeCurrentStatusHistory(workOrderId, leftAt);
        if (updated != 1) {
            throw new IllegalStateException("关闭状态历史必须恰好更新 1 行: work_order_id="
                    + workOrderId + ", updated=" + updated + ", left_at=" + leftAt);
        }
    }

    @Override
    public void insertStatusHistory(long workOrderId, String fromStatus, String toStatus,
                                    Long operatorId, Instant enteredAt) {
        mapper().insertStatusHistory(workOrderId, fromStatus, toStatus, operatorId, enteredAt);
    }

    @Override
    public int nextOrderNoSequence(String bizDate) {
        mapper().insertSequenceRowIfAbsent(bizDate);
        Integer current = mapper().selectSequenceForUpdate(bizDate);
        int next = (current == null ? 0 : current) + 1;
        mapper().updateSequence(bizDate, next);
        return next;
    }

    private static boolean isActiveDedupKeyViolation(DuplicateKeyException exception) {
        String message = exception.getMessage();
        return message != null && message.contains("active_dedup_key");
    }

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}