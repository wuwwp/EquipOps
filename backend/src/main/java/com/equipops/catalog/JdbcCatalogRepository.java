package com.equipops.catalog;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcCatalogRepository implements CatalogRepository {

    private static final String EQUIPMENT_COLUMNS = "e.id, e.asset_code, e.name, e.equipment_type, e.workshop, "
            + "e.location, e.criticality, e.status, e.commissioned_on, e.created_at, e.updated_at";
    private static final String SELECT_EQUIPMENT_BY_ACTIVE_TOKEN = "select " + EQUIPMENT_COLUMNS
            + " from qr_token q join equipment e on e.id = q.equipment_id "
            + "where q.token = ? and q.status = 'active'";
    private static final String SELECT_EQUIPMENT_PAGE = "select " + EQUIPMENT_COLUMNS
            + " from equipment e order by e.created_at desc, e.id desc limit ? offset ?";
    private static final String SELECT_EQUIPMENT_BY_ID = "select " + EQUIPMENT_COLUMNS
            + " from equipment e where e.id = ?";
    private static final String COUNT_EQUIPMENT = "select count(*) from equipment";
    private static final String SELECT_ACTIVE_DOWNTIME = "select id, started_at, reason, status from downtime "
            + "where equipment_id = ? and status = 'active' order by id desc limit 1";
    private static final String SELECT_OPEN_WORK_ORDERS = "select id, order_no, status, fault_type_code "
            + "from work_order where equipment_id = ? and status in ("
            + "'pending_dispatch', 'assigned', 'accepted', 'in_progress', 'paused', "
            + "'pending_acceptance', 'returned') order by id asc";
    private static final String SELECT_ACTIVE_FAULT_TYPES = "select code, name, default_priority, equipment_type "
            + "from fault_type where active = 1 order by code asc";

    private final JdbcTemplate jdbcTemplate;

    public JdbcCatalogRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<EquipmentRecord> findEquipmentByActiveQrToken(String token) {
        return jdbcTemplate.query(SELECT_EQUIPMENT_BY_ACTIVE_TOKEN, this::mapEquipment, token)
                .stream().findFirst();
    }

    @Override
    public List<EquipmentRecord> findEquipment(int page, int size) {
        long offset = (long) (page - 1) * size;
        return jdbcTemplate.query(SELECT_EQUIPMENT_PAGE, this::mapEquipment, size, offset);
    }

    @Override
    public long countEquipment() {
        Long count = jdbcTemplate.queryForObject(COUNT_EQUIPMENT, Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public Optional<EquipmentRecord> findEquipmentById(long id) {
        return jdbcTemplate.query(SELECT_EQUIPMENT_BY_ID, this::mapEquipment, id)
                .stream().findFirst();
    }

    @Override
    public Optional<ActiveDowntimeRecord> findActiveDowntime(long equipmentId) {
        return jdbcTemplate.query(SELECT_ACTIVE_DOWNTIME, (resultSet, rowNumber) ->
                new ActiveDowntimeRecord(
                        resultSet.getLong("id"),
                        toInstant(resultSet.getObject("started_at", LocalDateTime.class)),
                        resultSet.getString("reason"),
                        resultSet.getString("status")), equipmentId)
                .stream().findFirst();
    }

    @Override
    public List<OpenWorkOrderRecord> findOpenWorkOrders(long equipmentId) {
        return jdbcTemplate.query(SELECT_OPEN_WORK_ORDERS, (resultSet, rowNumber) ->
                new OpenWorkOrderRecord(
                        resultSet.getLong("id"),
                        resultSet.getString("order_no"),
                        resultSet.getString("status"),
                        resultSet.getString("fault_type_code")), equipmentId);
    }

    @Override
    public List<FaultTypeRecord> findActiveFaultTypes() {
        return jdbcTemplate.query(SELECT_ACTIVE_FAULT_TYPES, (resultSet, rowNumber) ->
                new FaultTypeRecord(
                        resultSet.getString("code"),
                        resultSet.getString("name"),
                        resultSet.getString("default_priority"),
                        resultSet.getString("equipment_type")));
    }

    private EquipmentRecord mapEquipment(ResultSet resultSet, int rowNumber) throws SQLException {
        LocalDate commissionedOn = resultSet.getObject("commissioned_on", LocalDate.class);
        return new EquipmentRecord(
                resultSet.getLong("id"),
                resultSet.getString("asset_code"),
                resultSet.getString("name"),
                resultSet.getString("equipment_type"),
                resultSet.getString("workshop"),
                resultSet.getString("location"),
                resultSet.getString("criticality"),
                resultSet.getString("status"),
                commissionedOn,
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("updated_at", LocalDateTime.class)));
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
