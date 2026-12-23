package com.equipops.inventory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcInventoryRepository implements InventoryRepository {

    private static final String SPARE_PART_COLUMNS = "id, part_code, name, specification, unit, warehouse, "
            + "on_hand_quantity, reserved_quantity, available_quantity, issued_quantity, returned_quantity, "
            + "safety_stock, currency, unit_price, created_at, updated_at";
    private static final String SELECT_SPARE_PART_BY_ID = "select " + SPARE_PART_COLUMNS
            + " from spare_part where id = ?";
    private static final String SELECT_SPARE_PART_BY_ID_FOR_UPDATE = "select " + SPARE_PART_COLUMNS
            + " from spare_part where id = ? for update";
    private static final String SELECT_SPARE_PART_PAGE = "select " + SPARE_PART_COLUMNS
            + " from spare_part order by created_at desc, id asc limit ? offset ?";
    private static final String COUNT_SPARE_PARTS = "select count(*) from spare_part";
    private static final String UPDATE_INCREASE_ON_HAND = "update spare_part "
            + "set on_hand_quantity = on_hand_quantity + ?, updated_at = ? where id = ?";
    private static final String UPDATE_RESERVE = "update spare_part "
            + "set reserved_quantity = reserved_quantity + ?, updated_at = ? "
            + "where id = ? and on_hand_quantity - reserved_quantity >= ?";
    private static final String INSERT_STOCK_MOVEMENT = "insert into stock_movement "
            + "(part_id, work_order_id, reservation_id, `type`, quantity, operator_id, note, created_at) "
            + "values (?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String INSERT_RESERVATION = "insert into spare_part_reservation "
            + "(work_order_id, part_id, quantity, issued_quantity, released_quantity, returned_quantity, "
            + "status, created_by, created_at, updated_at) "
            + "values (?, ?, ?, 0, 0, 0, 'active', ?, ?, ?)";
    private static final String MOVEMENT_COLUMNS = "id, part_id, work_order_id, reservation_id, `type`, "
            + "quantity, operator_id, note, created_at";
    private static final String SELECT_MOVEMENTS_BY_PART = "select " + MOVEMENT_COLUMNS
            + " from stock_movement where part_id = ? order by created_at desc, id desc limit ? offset ?";
    private static final String SELECT_ALL_MOVEMENTS_BY_PART = "select " + MOVEMENT_COLUMNS
            + " from stock_movement where part_id = ? order by id asc";
    private static final String SELECT_MOVEMENTS_BY_NOTE_FOR_UPDATE = "select " + MOVEMENT_COLUMNS
            + " from stock_movement where part_id = ? and note = ? order by id asc for update";
    private static final String COUNT_MOVEMENTS_BY_PART = "select count(*) from stock_movement where part_id = ?";
    private static final String SELECT_MOVEMENTS_BY_WORK_ORDER = "select " + MOVEMENT_COLUMNS
            + " from stock_movement where work_order_id = ? order by id asc";
    private static final String SELECT_LATEST_ISSUE_MOVEMENT_ID = "select coalesce(max(id), 0) "
            + "from stock_movement where work_order_id = ? and `type` = 'issue'";
    private static final String SELECT_RESERVATIONS_COLUMNS = "select r.id, r.work_order_id, r.part_id, "
            + "p.part_code, p.name, p.unit, r.quantity, r.issued_quantity, r.released_quantity, "
            + "r.returned_quantity, r.status, r.created_by, r.created_at, r.updated_at, "
            + "p.unit_price, p.currency "
            + "from spare_part_reservation r join spare_part p on p.id = r.part_id ";
    private static final String SELECT_RESERVATIONS_BY_WORK_ORDER = SELECT_RESERVATIONS_COLUMNS
            + "where r.work_order_id = ? order by r.id asc";
    private static final String SELECT_RESERVATIONS_BY_WORK_ORDER_FOR_UPDATE = SELECT_RESERVATIONS_COLUMNS
            + "where r.work_order_id = ? and r.status in ('active', 'partially_issued', 'issued', 'released') "
            + "order by r.id asc for update of r";
    private static final String SELECT_RESERVATIONS_BY_PART = SELECT_RESERVATIONS_COLUMNS
            + "where r.part_id = ? order by r.id asc";
    private static final String SELECT_RESERVATION_BY_ID = SELECT_RESERVATIONS_COLUMNS
            + "where r.id = ?";
    private static final String SELECT_RESERVATION_BY_ID_FOR_UPDATE = SELECT_RESERVATIONS_COLUMNS
            + "where r.id = ? for update";
    private static final String UPDATE_ISSUE_RESERVATION = "update spare_part_reservation "
            + "set status = case when issued_quantity + released_quantity + ? = quantity "
            + "then 'issued' else 'partially_issued' end, "
            + "issued_quantity = issued_quantity + ?, updated_at = ? "
            + "where id = ? and status in ('active', 'partially_issued') "
            + "and quantity - issued_quantity - released_quantity >= ?";
    private static final String UPDATE_ISSUE_STOCK = "update spare_part "
            + "set on_hand_quantity = on_hand_quantity - ?, reserved_quantity = reserved_quantity - ?, "
            + "issued_quantity = issued_quantity + ?, updated_at = ? "
            + "where id = ? and on_hand_quantity >= ?";
    private static final String UPDATE_RETURN_RESERVATION = "update spare_part_reservation "
            + "set status = case when returned_quantity + ? = issued_quantity then 'returned' else status end, "
            + "released_quantity = released_quantity + ?, "
            + "returned_quantity = returned_quantity + ?, updated_at = ? "
            + "where id = ? and status in ('issued', 'partially_issued', 'released') "
            + "and issued_quantity > 0 and issued_quantity - returned_quantity >= ?";
    private static final String UPDATE_RETURN_STOCK = "update spare_part "
            + "set on_hand_quantity = on_hand_quantity + ?, returned_quantity = returned_quantity + ?, "
            + "reserved_quantity = reserved_quantity - ?, updated_at = ? "
            + "where id = ? and returned_quantity + ? <= issued_quantity and reserved_quantity >= ?";
    private static final String UPDATE_RELEASE_RESERVATION = "update spare_part_reservation "
            + "set released_quantity = released_quantity + ?, status = 'released', updated_at = ? "
            + "where id = ? and status in ('active', 'partially_issued') "
            + "and quantity - issued_quantity - released_quantity = ?";
    private static final String UPDATE_REDUCE_RESERVED = "update spare_part "
            + "set reserved_quantity = reserved_quantity - ?, updated_at = ? "
            + "where id = ? and reserved_quantity >= ?";
    private static final String SELECT_WORK_ORDER_SCOPE = "select w.id, w.assigned_to, w.reporter_id, "
            + "w.equipment_id, e.workshop from work_order w "
            + "join equipment e on e.id = w.equipment_id where w.id = ?";
    private static final String COUNT_ACTIVE_RESERVATIONS = "select count(*) from spare_part_reservation "
            + "where work_order_id = ? and status in ('active', 'partially_issued')";
    private static final String COUNT_PENDING_RETURNS = "select count(*) from spare_part_reservation r "
            + "join work_order w on w.id = r.work_order_id "
            + "where w.status = 'cancelled' and r.issued_quantity - r.returned_quantity > 0";
    private static final String SELECT_PENDING_RETURNS = "select r.id as reservation_id, r.work_order_id, "
            + "w.order_no, w.updated_at as cancelled_at, r.part_id, p.part_code, p.name as part_name, "
            + "p.unit, r.issued_quantity, r.returned_quantity, "
            + "r.issued_quantity - r.returned_quantity as pending_return_quantity "
            + "from spare_part_reservation r "
            + "join work_order w on w.id = r.work_order_id "
            + "join spare_part p on p.id = r.part_id "
            + "where w.status = 'cancelled' and r.issued_quantity - r.returned_quantity > 0 "
            + "order by w.updated_at desc, r.id asc limit ? offset ?";

    private final JdbcTemplate jdbcTemplate;

    public JdbcInventoryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<SparePartRecord> findSparePartById(long id) {
        return jdbcTemplate.query(SELECT_SPARE_PART_BY_ID, this::mapSparePart, id)
                .stream().findFirst();
    }

    @Override
    public Optional<SparePartRecord> lockSparePartById(long id) {
        return jdbcTemplate.query(SELECT_SPARE_PART_BY_ID_FOR_UPDATE, this::mapSparePart, id)
                .stream().findFirst();
    }

    @Override
    public List<SparePartRecord> findSpareParts(int page, int size) {
        long offset = (long) (page - 1) * size;
        return jdbcTemplate.query(SELECT_SPARE_PART_PAGE, this::mapSparePart, size, offset);
    }

    @Override
    public long countSpareParts() {
        Long count = jdbcTemplate.queryForObject(COUNT_SPARE_PARTS, Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public int incrementOnHand(long partId, BigDecimal quantity, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_INCREASE_ON_HAND,
                quantity, toLocalDateTime(updatedAt), partId);
    }

    @Override
    public int reserveQuantity(long partId, BigDecimal quantity, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_RESERVE,
                quantity, toLocalDateTime(updatedAt), partId, quantity);
    }

    @Override
    public long insertStockMovement(long partId, Long workOrderId, Long reservationId, String type,
                                    BigDecimal quantity, long operatorId, String note, Instant createdAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_STOCK_MOVEMENT, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, partId);
            setNullableLong(statement, 2, workOrderId);
            setNullableLong(statement, 3, reservationId);
            statement.setString(4, type);
            statement.setBigDecimal(5, quantity);
            statement.setLong(6, operatorId);
            if (note == null) {
                statement.setNull(7, Types.VARCHAR);
            } else {
                statement.setString(7, note);
            }
            statement.setObject(8, toLocalDateTime(createdAt));
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain stock movement id");
        }
        return key.longValue();
    }

    @Override
    public long insertReservation(long workOrderId, long partId, BigDecimal quantity, long createdBy,
                                  Instant createdAt, Instant updatedAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_RESERVATION, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, workOrderId);
            statement.setLong(2, partId);
            statement.setBigDecimal(3, quantity);
            statement.setLong(4, createdBy);
            statement.setObject(5, toLocalDateTime(createdAt));
            statement.setObject(6, toLocalDateTime(updatedAt));
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain spare part reservation id");
        }
        return key.longValue();
    }

    @Override
    public List<StockMovementRecord> findMovementsByPartId(long partId, int page, int size) {
        long offset = (long) (page - 1) * size;
        return jdbcTemplate.query(SELECT_MOVEMENTS_BY_PART, this::mapMovement, partId, size, offset);
    }

    @Override
    public List<StockMovementRecord> findAllMovementsByPartId(long partId) {
        return jdbcTemplate.query(SELECT_ALL_MOVEMENTS_BY_PART, this::mapMovement, partId);
    }

    @Override
    public List<StockMovementRecord> findMovementsByNoteForUpdate(long partId, String note) {
        return jdbcTemplate.query(SELECT_MOVEMENTS_BY_NOTE_FOR_UPDATE, this::mapMovement, partId, note);
    }

    @Override
    public long countMovementsByPartId(long partId) {
        Long count = jdbcTemplate.queryForObject(COUNT_MOVEMENTS_BY_PART, Long.class, partId);
        return count == null ? 0L : count;
    }

    @Override
    public List<ReservationRecord> findReservationsByPartId(long partId) {
        return jdbcTemplate.query(SELECT_RESERVATIONS_BY_PART, this::mapReservation, partId);
    }

    @Override
    public List<ReservationRecord> findReservationsByWorkOrderId(long workOrderId) {
        return jdbcTemplate.query(SELECT_RESERVATIONS_BY_WORK_ORDER, this::mapReservation, workOrderId);
    }

    @Override
    public List<ReservationRecord> lockReservationsByWorkOrderId(long workOrderId) {
        return jdbcTemplate.query(SELECT_RESERVATIONS_BY_WORK_ORDER_FOR_UPDATE, this::mapReservation, workOrderId);
    }

    private ReservationRecord mapReservation(java.sql.ResultSet resultSet, int rowNumber)
            throws java.sql.SQLException {
        return new ReservationRecord(
                resultSet.getLong("id"),
                resultSet.getLong("work_order_id"),
                resultSet.getLong("part_id"),
                resultSet.getString("part_code"),
                resultSet.getString("name"),
                resultSet.getString("unit"),
                scale2(resultSet.getBigDecimal("quantity")),
                scale2(resultSet.getBigDecimal("issued_quantity")),
                scale2(resultSet.getBigDecimal("released_quantity")),
                scale2(resultSet.getBigDecimal("returned_quantity")),
                resultSet.getString("status"),
                resultSet.getLong("created_by"),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("updated_at", LocalDateTime.class)),
                scale2(resultSet.getBigDecimal("unit_price")),
                resultSet.getString("currency"));
    }

    @Override
    public List<StockMovementRecord> findMovementsByWorkOrderId(long workOrderId) {
        return jdbcTemplate.query(SELECT_MOVEMENTS_BY_WORK_ORDER, this::mapMovement, workOrderId);
    }

    @Override
    public long findLatestIssueMovementId(long workOrderId) {
        Long latest = jdbcTemplate.queryForObject(
                SELECT_LATEST_ISSUE_MOVEMENT_ID, Long.class, workOrderId);
        return latest == null ? 0L : latest;
    }

    @Override
    public Optional<ReservationRecord> findReservationById(long id) {
        return jdbcTemplate.query(SELECT_RESERVATION_BY_ID, this::mapReservation, id)
                .stream().findFirst();
    }

    @Override
    public Optional<ReservationRecord> lockReservationById(long id) {
        return jdbcTemplate.query(SELECT_RESERVATION_BY_ID_FOR_UPDATE, this::mapReservation, id)
                .stream().findFirst();
    }

    @Override
    public int issueReservation(long reservationId, BigDecimal quantity, Instant updatedAt) {
        LocalDateTime now = toLocalDateTime(updatedAt);
        return jdbcTemplate.update(UPDATE_ISSUE_RESERVATION,
                quantity, quantity, now, reservationId, quantity);
    }

    @Override
    public int issueStock(long partId, BigDecimal quantity, Instant updatedAt) {
        LocalDateTime now = toLocalDateTime(updatedAt);
        return jdbcTemplate.update(UPDATE_ISSUE_STOCK,
                quantity, quantity, quantity, now, partId, quantity);
    }

    @Override
    public int returnReservation(long reservationId, BigDecimal quantity, BigDecimal releaseRemaining,
                                 Instant updatedAt) {
        LocalDateTime now = toLocalDateTime(updatedAt);
        return jdbcTemplate.update(UPDATE_RETURN_RESERVATION,
                quantity, releaseRemaining, quantity, now, reservationId, quantity);
    }

    @Override
    public int returnStock(long partId, BigDecimal quantity, BigDecimal reservedRelease, Instant updatedAt) {
        LocalDateTime now = toLocalDateTime(updatedAt);
        return jdbcTemplate.update(UPDATE_RETURN_STOCK,
                quantity, quantity, reservedRelease, now, partId, quantity, reservedRelease);
    }

    @Override
    public int releaseReservation(long reservationId, BigDecimal remainingQuantity, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_RELEASE_RESERVATION,
                remainingQuantity, toLocalDateTime(updatedAt), reservationId, remainingQuantity);
    }

    @Override
    public int reduceReserved(long partId, BigDecimal quantity, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_REDUCE_RESERVED,
                quantity, toLocalDateTime(updatedAt), partId, quantity);
    }

    @Override
    public boolean hasActiveReservationForWorkOrder(long workOrderId) {
        Integer count = jdbcTemplate.queryForObject(COUNT_ACTIVE_RESERVATIONS, Integer.class, workOrderId);
        return count != null && count > 0;
    }

    @Override
    public List<PendingReturnRecord> findPendingReturns(int page, int size) {
        long offset = (long) (page - 1) * size;
        return jdbcTemplate.query(SELECT_PENDING_RETURNS, this::mapPendingReturn, size, offset);
    }

    @Override
    public long countPendingReturns() {
        Long count = jdbcTemplate.queryForObject(COUNT_PENDING_RETURNS, Long.class);
        return count == null ? 0L : count;
    }

    private PendingReturnRecord mapPendingReturn(java.sql.ResultSet resultSet, int rowNumber)
            throws java.sql.SQLException {
        return new PendingReturnRecord(
                resultSet.getLong("reservation_id"),
                resultSet.getLong("work_order_id"),
                resultSet.getString("order_no"),
                toInstant(resultSet.getObject("cancelled_at", LocalDateTime.class)),
                resultSet.getLong("part_id"),
                resultSet.getString("part_code"),
                resultSet.getString("part_name"),
                resultSet.getString("unit"),
                scale2(resultSet.getBigDecimal("issued_quantity")),
                scale2(resultSet.getBigDecimal("returned_quantity")),
                scale2(resultSet.getBigDecimal("pending_return_quantity")));
    }

    @Override
    public Optional<WorkOrderScopeRecord> findWorkOrderScope(long workOrderId) {
        return jdbcTemplate.query(SELECT_WORK_ORDER_SCOPE, (resultSet, rowNumber) ->
                new WorkOrderScopeRecord(
                        resultSet.getLong("id"),
                        resultSet.getObject("assigned_to", Long.class),
                        resultSet.getObject("reporter_id", Long.class),
                        resultSet.getLong("equipment_id"),
                        resultSet.getString("workshop")), workOrderId)
                .stream().findFirst();
    }

    private SparePartRecord mapSparePart(java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        return new SparePartRecord(
                resultSet.getLong("id"),
                resultSet.getString("part_code"),
                resultSet.getString("name"),
                resultSet.getString("specification"),
                resultSet.getString("unit"),
                resultSet.getString("warehouse"),
                scale2(resultSet.getBigDecimal("on_hand_quantity")),
                scale2(resultSet.getBigDecimal("reserved_quantity")),
                scale2(resultSet.getBigDecimal("available_quantity")),
                scale2(resultSet.getBigDecimal("issued_quantity")),
                scale2(resultSet.getBigDecimal("returned_quantity")),
                scale2(resultSet.getBigDecimal("safety_stock")),
                resultSet.getString("currency"),
                scale2(resultSet.getBigDecimal("unit_price")),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("updated_at", LocalDateTime.class)));
    }

    private StockMovementRecord mapMovement(java.sql.ResultSet resultSet, int rowNumber)
            throws java.sql.SQLException {
        return new StockMovementRecord(
                resultSet.getLong("id"),
                resultSet.getLong("part_id"),
                resultSet.getObject("work_order_id", Long.class),
                resultSet.getObject("reservation_id", Long.class),
                resultSet.getString("type"),
                scale2(resultSet.getBigDecimal("quantity")),
                resultSet.getLong("operator_id"),
                resultSet.getString("note"),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)));
    }

    private static void setNullableLong(PreparedStatement statement, int index, Long value)
            throws java.sql.SQLException {
        if (value == null) {
            statement.setNull(index, Types.BIGINT);
        } else {
            statement.setLong(index, value);
        }
    }

    private static BigDecimal scale2(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
