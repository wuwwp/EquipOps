package com.equipops.workorder.query;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.equipops.shared.security.WorkOrderScope;
import com.equipops.shared.security.WorkOrderScopeSql;

/**
 * JDBC read model for work-order list/detail projections. All predicates,
 * including role data scope, are pushed into SQL so pagination totals and
 * filtering stay consistent under concurrent writes.
 */
@Repository
public class JdbcWorkOrderQueryRepository implements WorkOrderQueryRepository {

    private static final String ROW_COLUMNS = "wo.id, wo.order_no, wo.equipment_id, e.asset_code, "
            + "e.name as equipment_name, e.workshop, wo.equipment_type, wo.status, wo.fault_type_code, "
            + "ft.name as fault_type_name, wo.priority, wo.title, wo.description, wo.is_downtime, "
            + "wo.reporter_id, wo.assigned_to, wo.assigned_by, wo.assigned_at, wo.accepted_at, "
            + "wo.start_repair_at, wo.submit_acceptance_at, wo.first_submitted_at, "
            + "wo.accepted_acceptance_at, wo.closed_at, wo.closed_by, wo.cancel_reason, wo.sla_class, "
            + "wo.created_at, wo.updated_at";
    private static final String FROM_JOIN = " from work_order wo "
            + "join equipment e on e.id = wo.equipment_id "
            + "join fault_type ft on ft.code = wo.fault_type_code ";
    private static final String SELECT_WORK_ORDER_BY_ID = "select " + ROW_COLUMNS + FROM_JOIN
            + "where wo.id = ?";
    private static final String SELECT_WORK_ORDER_ACCESS_BY_ID = "select wo.id, e.workshop, "
            + "wo.reporter_id, wo.assigned_to from work_order wo "
            + "join equipment e on e.id = wo.equipment_id where wo.id = ?";
    private static final String COUNT_SPARE_PART_LINKS = "select count(*) from ("
            + "select id from spare_part_reservation where work_order_id = ? "
            + "union all select id from stock_movement where work_order_id = ?) linked";

    private final JdbcTemplate jdbcTemplate;

    public JdbcWorkOrderQueryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public List<WorkOrderRow> findWorkOrders(WorkOrderFilter filter, WorkOrderScope scope, int page, int size) {
        Predicate predicate = buildPredicate(filter, scope);
        long offset = (long) (page - 1) * size;
        List<Object> args = new ArrayList<>(predicate.args());
        args.add(size);
        args.add(offset);
        String sql = "select " + ROW_COLUMNS + FROM_JOIN + predicate.whereSql()
                + "order by wo.created_at desc, wo.id desc limit ? offset ?";
        return jdbcTemplate.query(sql, this::mapRow, args.toArray());
    }

    @Override
    public long countWorkOrders(WorkOrderFilter filter, WorkOrderScope scope) {
        Predicate predicate = buildPredicate(filter, scope);
        String sql = "select count(*)" + FROM_JOIN + predicate.whereSql();
        Long total = jdbcTemplate.queryForObject(sql, Long.class, predicate.args().toArray());
        return total == null ? 0L : total;
    }

    @Override
    public Optional<WorkOrderRow> findWorkOrderById(long id) {
        return jdbcTemplate.query(SELECT_WORK_ORDER_BY_ID, this::mapRow, id)
                .stream().findFirst();
    }

    @Override
    public Optional<WorkOrderAccessRow> findWorkOrderAccessById(long id) {
        return jdbcTemplate.query(SELECT_WORK_ORDER_ACCESS_BY_ID, (resultSet, rowNumber) ->
                new WorkOrderAccessRow(
                        resultSet.getLong("id"),
                        resultSet.getString("workshop"),
                        resultSet.getObject("reporter_id", Long.class),
                        resultSet.getObject("assigned_to", Long.class)),
                id).stream().findFirst();
    }

    @Override
    public boolean hasSparePartLink(long workOrderId) {
        Long count = jdbcTemplate.queryForObject(
                COUNT_SPARE_PART_LINKS, Long.class, workOrderId, workOrderId);
        return count != null && count > 0;
    }

    private Predicate buildPredicate(WorkOrderFilter filter, WorkOrderScope scope) {
        StringBuilder sql = new StringBuilder("where 1 = 1 ");
        List<Object> args = new ArrayList<>();
        if (filter.status() != null) {
            sql.append("and wo.status = ? ");
            args.add(filter.status());
        }
        if (filter.equipmentId() != null) {
            sql.append("and wo.equipment_id = ? ");
            args.add(filter.equipmentId());
        }
        if (filter.assignedTo() != null) {
            sql.append("and wo.assigned_to = ? ");
            args.add(filter.assignedTo());
        }
        if (filter.faultTypeCode() != null) {
            sql.append("and wo.fault_type_code = ? ");
            args.add(filter.faultTypeCode());
        }
        if (filter.slaClass() != null) {
            sql.append("and wo.sla_class = ? ");
            args.add(filter.slaClass());
        }
        WorkOrderScopeSql.Fragment scopeSql = WorkOrderScopeSql.predicate(
                scope, "e.workshop", "wo.reporter_id", "wo.assigned_to", "wo.id");
        if (!scopeSql.sql().isEmpty()) {
            sql.append("and ").append(scopeSql.sql()).append(' ');
            args.addAll(scopeSql.args());
        }
        return new Predicate(sql.toString(), args);
    }

    private WorkOrderRow mapRow(java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        return new WorkOrderRow(
                resultSet.getLong("id"),
                resultSet.getString("order_no"),
                resultSet.getLong("equipment_id"),
                resultSet.getString("asset_code"),
                resultSet.getString("equipment_name"),
                resultSet.getString("workshop"),
                resultSet.getString("equipment_type"),
                resultSet.getString("status"),
                resultSet.getString("fault_type_code"),
                resultSet.getString("fault_type_name"),
                resultSet.getString("priority"),
                resultSet.getString("title"),
                resultSet.getString("description"),
                resultSet.getBoolean("is_downtime"),
                resultSet.getObject("reporter_id", Long.class),
                resultSet.getObject("assigned_to", Long.class),
                resultSet.getObject("assigned_by", Long.class),
                toInstant(resultSet.getObject("assigned_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("accepted_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("start_repair_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("submit_acceptance_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("first_submitted_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("accepted_acceptance_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("closed_at", LocalDateTime.class)),
                resultSet.getObject("closed_by", Long.class),
                resultSet.getString("cancel_reason"),
                resultSet.getString("sla_class"),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("updated_at", LocalDateTime.class)));
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private record Predicate(String whereSql, List<Object> args) {
    }
}
