package com.equipops.workorder.query;

import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;

import com.equipops.shared.security.WorkOrderScope;

/**
 * MyBatis XML implementation of the read-only work-order query port. Scope
 * predicates are kept inside the SQL so list and count stay consistent.
 */
@Repository
public class MyBatisWorkOrderQueryRepository implements WorkOrderQueryRepository {

    private final WorkOrderQueryMapper mapper;

    public MyBatisWorkOrderQueryRepository(ObjectProvider<WorkOrderQueryMapper> mapperProvider) {
        this.mapper = mapperProvider.getIfAvailable();
    }

    private WorkOrderQueryMapper mapper() {
        if (mapper == null) {
            throw new IllegalStateException("WorkOrderQueryMapper is unavailable in this application context");
        }
        return mapper;
    }

    @Override
    public List<WorkOrderRow> findWorkOrders(WorkOrderFilter filter, WorkOrderScope scope, int page, int size) {
        long offset = (long) (page - 1) * size;
        return mapper().findWorkOrders(filter, scopeName(scope), scope.workshop(), scope.actorId(), size, offset);
    }

    @Override
    public long countWorkOrders(WorkOrderFilter filter, WorkOrderScope scope) {
        return mapper().countWorkOrders(filter, scopeName(scope), scope.workshop(), scope.actorId());
    }

    @Override
    public Optional<WorkOrderRow> findWorkOrderById(long id) {
        return Optional.ofNullable(mapper().findWorkOrderById(id));
    }

    @Override
    public Optional<WorkOrderAccessRow> findWorkOrderAccessById(long id) {
        return Optional.ofNullable(mapper().findWorkOrderAccessById(id));
    }

    @Override
    public boolean hasSparePartLink(long workOrderId) {
        return mapper().countSparePartLinks(workOrderId) > 0;
    }

    private static String scopeName(WorkOrderScope scope) {
        if (scope == null) {
            throw new IllegalArgumentException("Work order scope is required");
        }
        return scope.kind().name();
    }
}