package com.equipops.workorder.query;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderAccessRow;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderFilter;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;

@Mapper
public interface WorkOrderQueryMapper {

    List<WorkOrderRow> findWorkOrders(@Param("filter") WorkOrderFilter filter,
                                      @Param("scopeKind") String scopeKind,
                                      @Param("scopeWorkshop") String scopeWorkshop,
                                      @Param("scopeActorId") long scopeActorId,
                                      @Param("limit") int limit,
                                      @Param("offset") long offset);

    long countWorkOrders(@Param("filter") WorkOrderFilter filter,
                         @Param("scopeKind") String scopeKind,
                         @Param("scopeWorkshop") String scopeWorkshop,
                         @Param("scopeActorId") long scopeActorId);

    WorkOrderRow findWorkOrderById(@Param("id") long id);

    WorkOrderAccessRow findWorkOrderAccessById(@Param("id") long id);

    long countSparePartLinks(@Param("workOrderId") long workOrderId);
}