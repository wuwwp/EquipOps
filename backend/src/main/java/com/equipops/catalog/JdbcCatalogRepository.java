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

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class JdbcCatalogRepository implements CatalogRepository {

    private static final String EQUIPMENT_COLUMNS = "e.id, e.asset_code, e.name, e.equipment_type, e.workshop, "
            + "e.location, e.criticality, e.status, e.commissioned_on, e.created_at, e.updated_at";
    private static final String FAULT_TYPE_DETAIL_COLUMNS = "code, name, default_priority, equipment_type, aliases";
    private static final String SELECT_EQUIPMENT_BY_ACTIVE_TOKEN = "select " + EQUIPMENT_COLUMNS
            + " from qr_token q join equipment e on e.id = q.equipment_id "
            + "where q.token = ? and q.status = 'active'";
    private static final String SELECT_EQUIPMENT_PAGE = "select " + EQUIPMENT_COLUMNS
            + " from equipment e order by e.created_at desc, e.id desc limit ? offset ?";
    private static final String SELECT_EQUIPMENT_BY_ID = "select " + EQUIPMENT_COLUMNS
            + " from equipment e where e.id = ?";
    private static final String SELECT_EQUIPMENT_BY_ID_FOR_UPDATE = "select " + EQUIPMENT_COLUMNS
            + " from equipment e where e.id = ? for update";
    private static final String SELECT_EQUIPMENT_BY_ASSET_FOR_UPDATE = "select " + EQUIPMENT_COLUMNS
            + " from equipment e where e.asset_code = ? for update";
    private static final String UPDATE_EQUIPMENT_STATUS = "update equipment set status = ?, updated_at = ? "
            + "where id = ?";
    private static final String COUNT_EQUIPMENT = "select count(*) from equipment";
    private static final String SELECT_ACTIVE_DOWNTIME = "select id, started_at, reason, status from downtime "
            + "where equipment_id = ? and status = 'active' order by id desc limit 1";
    private static final String COUNT_ACTIVE_DOWNTIME_LINK = "select count(*) from downtime_work_order dwo "
            + "join downtime d on d.id = dwo.downtime_id "
            + "where d.equipment_id = ? and d.status = 'active' and dwo.work_order_id = ?";
    private static final String SELECT_OPEN_WORK_ORDERS = "select id, order_no, status, fault_type_code "
            + "from work_order where equipment_id = ? and status in ("
            + "'pending_dispatch', 'assigned', 'accepted', 'in_progress', 'paused', "
            + "'pending_acceptance', 'returned') order by id asc";
    private static final String SELECT_ACTIVE_FAULT_TYPES = "select code, name, default_priority, equipment_type "
            + "from fault_type where active = 1 order by code asc";
    private static final String SELECT_ACTIVE_FAULT_TYPE_DETAIL = "select " + FAULT_TYPE_DETAIL_COLUMNS
            + " from fault_type where code = ? and active = 1";
    private static final String SELECT_ACTIVE_FAULT_TYPE_DETAILS = "select " + FAULT_TYPE_DETAIL_COLUMNS
            + " from fault_type where active = 1 order by code asc";

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;

    public JdbcCatalogRepository(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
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
    public Optional<EquipmentRecord> lockEquipmentById(long id) {
        return jdbcTemplate.query(SELECT_EQUIPMENT_BY_ID_FOR_UPDATE, this::mapEquipment, id)
                .stream().findFirst();
    }

    @Override
    public Optional<EquipmentRecord> lockEquipmentByAssetCode(String assetCode) {
        return jdbcTemplate.query(SELECT_EQUIPMENT_BY_ASSET_FOR_UPDATE, this::mapEquipment, assetCode)
                .stream().findFirst();
    }

    @Override
    public Optional<FaultTypeDetailRecord> findActiveFaultTypeByCode(String code) {
        return jdbcTemplate.query(SELECT_ACTIVE_FAULT_TYPE_DETAIL, this::mapFaultTypeDetail, code)
                .stream().findFirst();
    }

    @Override
    public List<FaultTypeDetailRecord> findActiveFaultTypeDetails() {
        return jdbcTemplate.query(SELECT_ACTIVE_FAULT_TYPE_DETAILS, this::mapFaultTypeDetail);
    }

    @Override
    public void updateEquipmentStatus(long equipmentId, String status, Instant updatedAt) {
        jdbcTemplate.update(UPDATE_EQUIPMENT_STATUS, statement -> {
            statement.setString(1, status);
            statement.setObject(2, LocalDateTime.ofInstant(updatedAt, ZoneOffset.UTC));
            statement.setLong(3, equipmentId);
        });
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
    public boolean hasActiveDowntimeLinkedToWorkOrder(long equipmentId, long workOrderId) {
        Integer count = jdbcTemplate.queryForObject(
                COUNT_ACTIVE_DOWNTIME_LINK, Integer.class, equipmentId, workOrderId);
        return count != null && count > 0;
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

    private FaultTypeDetailRecord mapFaultTypeDetail(ResultSet resultSet, int rowNumber) throws SQLException {
        String aliasesJson = resultSet.getString("aliases");
        List<String> aliases;
        try {
            String[] parsed = aliasesJson == null
                    ? new String[0]
                    : jsonMapper.readValue(aliasesJson, String[].class);
            aliases = List.of(parsed);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Invalid fault_type.aliases JSON", exception);
        }
        return new FaultTypeDetailRecord(
                resultSet.getString("code"),
                resultSet.getString("name"),
                resultSet.getString("default_priority"),
                resultSet.getString("equipment_type"),
                aliases);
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
