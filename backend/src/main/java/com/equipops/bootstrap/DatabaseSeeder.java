package com.equipops.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import com.equipops.identity.AccountSecurityPolicy;
import com.equipops.shared.security.Role;

import com.equipops.inventory.InventoryRepository;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.inventory.InventoryMapper;
import com.equipops.inventory.MyBatisInventoryRepository;
import com.equipops.inventory.SparePartReceiveOperation;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.audit.JdbcAuditRecorder;
import com.equipops.shared.security.PasswordPolicy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Idempotent base seed for phase 1. Reference data and the spare-part catalog
 * are upserted; opening stock is created once through the shared normal
 * receive path (spare_part.on_hand increment + stock_movement receive + audit
 * row) in an independent READ COMMITTED transaction.
 */
public final class DatabaseSeeder {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final String OPENING_STOCK_STOREKEEPER = "storekeeper1";

    private DatabaseSeeder() {
    }

    /**
     * Opens an independent connection from the DataSource, runs the seed in a
     * READ COMMITTED transaction and commits, so a caller's older snapshot can
     * never hide a previously committed opening-stock movement.
     */
    public static void seed(DataSource dataSource, String demoPassword) throws SQLException {
        validatePassword(demoPassword);
        try (Connection connection = dataSource.getConnection()) {
            seed(connection, demoPassword);
        }
    }

    public static void seed(Connection connection, String demoPassword) throws SQLException {
        validatePassword(demoPassword);
        boolean originalAutoCommit = connection.getAutoCommit();
        int originalIsolation = connection.getTransactionIsolation();
        boolean isolationChanged = false;
        SqlSession seedSession = null;
        try {
            if (originalIsolation != Connection.TRANSACTION_READ_COMMITTED) {
                try {
                    connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                    isolationChanged = true;
                } catch (SQLException isolationException) {
                    if (originalAutoCommit) {
                        throw isolationException;
                    }
                    // A caller-owned transaction may already hold an old snapshot; the
                    // locking reads below still see the latest committed opening rows.
                }
            }
            connection.setAutoCommit(false);
            seedWorkshops(connection);
            seedEquipmentType(connection);
            seedFaultTypes(connection);
            seedUsers(connection, demoPassword);
            seedEquipmentAndQrTokens(connection);
            seedSpareParts(connection);
            seedSession = openSeedSqlSession(connection);
            seedOpeningStock(connection, seedSession);
            connection.commit();
        } catch (SQLException | RuntimeException exception) {
            try {
                connection.rollback();
            } catch (SQLException rollbackException) {
                exception.addSuppressed(rollbackException);
            }
            throw exception;
        } finally {
            if (seedSession != null) {
                seedSession.close();
            }
            try {
                connection.setAutoCommit(originalAutoCommit);
            } catch (SQLException ignored) {
                // Restoring connection state is best effort; the seed result is already decided.
            }
            if (isolationChanged) {
                try {
                    connection.setTransactionIsolation(originalIsolation);
                } catch (SQLException ignored) {
                    // See above.
                }
            }
        }
    }

    private static void validatePassword(String demoPassword) {
        if (!PasswordPolicy.isValid(demoPassword)) {
            throw new IllegalArgumentException(
                    "DEMO_PASSWORD must be at least 8 characters and contain both a letter and a digit");
        }
    }

    private static void seedWorkshops(Connection connection) throws SQLException {
        String sql = "insert into workshop (code, name) values (?, ?) "
                + "on duplicate key update name = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (SeedData.Workshop workshop : SeedData.WORKSHOPS) {
                statement.setString(1, workshop.code());
                statement.setString(2, workshop.name());
                statement.setString(3, workshop.name());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void seedEquipmentType(Connection connection) throws SQLException {
        String sql = "insert into equipment_type (code, name) values (?, ?) "
                + "on duplicate key update name = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, SeedData.EQUIPMENT_TYPE_CODE);
            statement.setString(2, SeedData.EQUIPMENT_TYPE_NAME);
            statement.setString(3, SeedData.EQUIPMENT_TYPE_NAME);
            statement.executeUpdate();
        }
    }

    private static void seedFaultTypes(Connection connection) throws SQLException {
        String sql = "insert into fault_type (code, name, aliases, equipment_type, default_priority, active) "
                + "values (?, ?, ?, ?, ?, 1) "
                + "on duplicate key update name = ?, aliases = ?, equipment_type = ?, default_priority = ?, active = 1";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (SeedData.FaultType faultType : SeedData.FAULT_TYPES) {
                statement.setString(1, faultType.code());
                statement.setString(2, faultType.name());
                statement.setString(3, faultType.aliasesJson());
                statement.setString(4, SeedData.EQUIPMENT_TYPE_CODE);
                statement.setString(5, faultType.defaultPriority());
                statement.setString(6, faultType.name());
                statement.setString(7, faultType.aliasesJson());
                statement.setString(8, SeedData.EQUIPMENT_TYPE_CODE);
                statement.setString(9, faultType.defaultPriority());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void seedUsers(Connection connection, String demoPassword) throws SQLException {
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
        String selectSql = "select id, role, workshop, enabled from `user` where username = ?";
        String insertSql = "insert into `user` "
                + "(username, password_hash, display_name, role, workshop, enabled) values (?, ?, ?, ?, ?, 1)";
        String updateSql = "update `user` set display_name = ?, role = ?, workshop = ? where id = ?";
        String revokeSql = "update user_session set revoked_at = current_timestamp(3), "
                + "revoke_reason = 'seed_security_change' where user_id = ? and revoked_at is null";

        try (PreparedStatement select = connection.prepareStatement(selectSql);
             PreparedStatement insert = connection.prepareStatement(insertSql);
             PreparedStatement update = connection.prepareStatement(updateSql);
             PreparedStatement revoke = connection.prepareStatement(revokeSql)) {
            for (SeedData.User user : SeedData.USERS) {
                select.setString(1, user.username());
                Long existingId = null;
                String existingRoleCode = null;
                String existingWorkshop = null;
                boolean existingEnabled = true;
                try (ResultSet resultSet = select.executeQuery()) {
                    if (resultSet.next()) {
                        existingId = resultSet.getLong(1);
                        existingRoleCode = resultSet.getString(2);
                        existingWorkshop = resultSet.getString(3);
                        existingEnabled = resultSet.getBoolean(4);
                    }
                }
                if (existingId == null) {
                    insert.setString(1, user.username());
                    insert.setString(2, encoder.encode(demoPassword));
                    insert.setString(3, user.displayName());
                    insert.setString(4, user.role());
                    if (user.workshop() == null) {
                        insert.setNull(5, Types.VARCHAR);
                    } else {
                        insert.setString(5, user.workshop());
                    }
                    insert.executeUpdate();
                } else {
                    Role existingRole = Role.fromClaim(existingRoleCode).orElse(null);
                    Role seededRole = Role.fromClaim(user.role()).orElse(null);
                    boolean securityChanged = existingRole == null || seededRole == null
                            || AccountSecurityPolicy.requiresSessionRevocation(
                                    existingRole, existingWorkshop, existingEnabled,
                                    seededRole, user.workshop(), existingEnabled);
                    update.setString(1, user.displayName());
                    update.setString(2, user.role());
                    if (user.workshop() == null) {
                        update.setNull(3, Types.VARCHAR);
                    } else {
                        update.setString(3, user.workshop());
                    }
                    update.setLong(4, existingId);
                    update.executeUpdate();
                    if (securityChanged) {
                        revoke.setLong(1, existingId);
                        revoke.executeUpdate();
                    }
                }
            }
        }
    }

    private static void seedEquipmentAndQrTokens(Connection connection) throws SQLException {
        String selectSql = "select id from equipment where asset_code = ?";
        String insertSql = "insert into equipment "
                + "(asset_code, name, equipment_type, workshop, location, criticality, status, commissioned_on) "
                + "values (?, ?, ?, ?, ?, ?, 'running', ?)";
        String updateSql = "update equipment set name = ?, equipment_type = ?, workshop = ?, location = ?, "
                + "criticality = ?, commissioned_on = ? where id = ?";
        String selectTokenSql = "select id from qr_token where equipment_id = ? and status = 'active' "
                + "order by id limit 1";
        String insertTokenSql = "insert into qr_token (equipment_id, token, status) values (?, ?, 'active')";
        String updateEquipmentTokenSql = "update equipment set qr_token_id = ? where id = ? "
                + "and (qr_token_id is null or qr_token_id <> ?)";

        try (PreparedStatement select = connection.prepareStatement(selectSql);
             PreparedStatement insert = connection.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS);
             PreparedStatement update = connection.prepareStatement(updateSql);
             PreparedStatement selectToken = connection.prepareStatement(selectTokenSql);
             PreparedStatement insertToken = connection.prepareStatement(insertTokenSql, Statement.RETURN_GENERATED_KEYS);
             PreparedStatement updateEquipmentToken = connection.prepareStatement(updateEquipmentTokenSql)) {
            for (SeedData.Equipment equipment : SeedData.EQUIPMENT) {
                select.setString(1, equipment.assetCode());
                Long equipmentId = null;
                try (ResultSet resultSet = select.executeQuery()) {
                    if (resultSet.next()) {
                        equipmentId = resultSet.getLong(1);
                    }
                }
                Date commissionedOn = equipment.commissionedOn() == null ? null : Date.valueOf(equipment.commissionedOn());
                if (equipmentId == null) {
                    insert.setString(1, equipment.assetCode());
                    insert.setString(2, equipment.name());
                    insert.setString(3, equipment.equipmentType());
                    insert.setString(4, equipment.workshop());
                    insert.setString(5, equipment.location());
                    insert.setString(6, equipment.criticality());
                    if (commissionedOn == null) {
                        insert.setNull(7, Types.DATE);
                    } else {
                        insert.setDate(7, commissionedOn);
                    }
                    insert.executeUpdate();
                    try (ResultSet keys = insert.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new SQLException("Failed to obtain equipment id for " + equipment.assetCode());
                        }
                        equipmentId = keys.getLong(1);
                    }
                } else {
                    update.setString(1, equipment.name());
                    update.setString(2, equipment.equipmentType());
                    update.setString(3, equipment.workshop());
                    update.setString(4, equipment.location());
                    update.setString(5, equipment.criticality());
                    if (commissionedOn == null) {
                        update.setNull(6, Types.DATE);
                    } else {
                        update.setDate(6, commissionedOn);
                    }
                    update.setLong(7, equipmentId);
                    update.executeUpdate();
                }

                Long activeTokenId = null;
                selectToken.setLong(1, equipmentId);
                try (ResultSet resultSet = selectToken.executeQuery()) {
                    if (resultSet.next()) {
                        activeTokenId = resultSet.getLong(1);
                    }
                }
                if (activeTokenId == null) {
                    insertToken.setLong(1, equipmentId);
                    insertToken.setString(2, randomQrToken());
                    insertToken.executeUpdate();
                    try (ResultSet keys = insertToken.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new SQLException("Failed to obtain qr_token id for " + equipment.assetCode());
                        }
                        activeTokenId = keys.getLong(1);
                    }
                }
                updateEquipmentToken.setLong(1, activeTokenId);
                updateEquipmentToken.setLong(2, equipmentId);
                updateEquipmentToken.setLong(3, activeTokenId);
                updateEquipmentToken.executeUpdate();
            }
        }
    }

    private static void seedSpareParts(Connection connection) throws SQLException {
        String sql = "insert into spare_part "
                + "(part_code, name, specification, unit, warehouse, safety_stock, currency, unit_price) "
                + "values (?, ?, ?, ?, ?, ?, ?, ?) "
                + "on duplicate key update name = ?, specification = ?, unit = ?, warehouse = ?, "
                + "safety_stock = ?, currency = ?, unit_price = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (SeedData.SparePart sparePart : SeedData.SPARE_PARTS) {
                statement.setString(1, sparePart.partCode());
                statement.setString(2, sparePart.name());
                statement.setString(3, sparePart.specification());
                statement.setString(4, sparePart.unit());
                statement.setString(5, sparePart.warehouse());
                statement.setBigDecimal(6, sparePart.safetyStock());
                statement.setString(7, sparePart.currency());
                statement.setBigDecimal(8, sparePart.unitPrice());
                statement.setString(9, sparePart.name());
                statement.setString(10, sparePart.specification());
                statement.setString(11, sparePart.unit());
                statement.setString(12, sparePart.warehouse());
                statement.setBigDecimal(13, sparePart.safetyStock());
                statement.setString(14, sparePart.currency());
                statement.setBigDecimal(15, sparePart.unitPrice());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void seedOpeningStock(Connection connection, SqlSession session) throws SQLException {
        Long storekeeperId = findUserId(connection, OPENING_STOCK_STOREKEEPER);
        if (storekeeperId == null) {
            throw new SQLException("Storekeeper user not found after user seed: " + OPENING_STOCK_STOREKEEPER);
        }
        JdbcTemplate jdbcTemplate = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        AuditRecorder auditRecorder = new SeedAuditRecorder(
                new JdbcAuditRecorder(jdbcTemplate, JSON_MAPPER));
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        InventoryRepository inventoryRepository = new MyBatisInventoryRepository(
                new StaticMapperProvider<>(session.getMapper(InventoryMapper.class)));
        SparePartReceiveOperation receiveOperation =
                new SparePartReceiveOperation(inventoryRepository, auditRecorder);
        for (SeedData.OpeningStock opening : SeedData.OPENING_STOCK) {
            BigDecimal quantity = opening.quantity().setScale(2, RoundingMode.UNNECESSARY);
            long partId = findPartIdByCode(jdbcTemplate, opening.partCode());
            SparePartRecord locked = inventoryRepository.lockSparePartById(partId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Opening stock spare part not found: " + opening.partCode()));
            List<StockMovementRecord> existing = inventoryRepository
                    .findMovementsByNoteForUpdate(partId, opening.note());
            if (!existing.isEmpty()) {
                verifyExistingOpeningStock(jdbcTemplate, opening, quantity, partId, storekeeperId, existing);
                continue;
            }
            receiveOperation.receiveLocked(
                    locked, quantity, opening.note(),
                    storekeeperId, "storekeeper", null, null, now);
        }
    }

    private static SqlSession openSeedSqlSession(Connection connection) {
        DataSource dataSource = new SingleConnectionDataSource(connection, true);
        Environment environment = new Environment("seed", new JdbcTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        try (InputStream input = Resources.getResourceAsStream("mapper/InventoryMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/InventoryMapper.xml",
                    configuration.getSqlFragments()).parse();
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to load InventoryMapper.xml", exception);
        }
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(configuration);
        return factory.openSession();
    }

    private static final class StaticMapperProvider<T> implements ObjectProvider<T> {

        private final T mapper;

        private StaticMapperProvider(T mapper) {
            this.mapper = mapper;
        }

        @Override
        public T getObject() {
            return mapper;
        }
    }

    private static long findPartIdByCode(JdbcTemplate jdbcTemplate, String partCode) throws SQLException {
        List<Long> ids = jdbcTemplate.queryForList(
                "select id from spare_part where part_code = ?", Long.class, partCode);
        if (ids.isEmpty()) {
            throw new SQLException("Opening stock spare part not found: " + partCode);
        }
        return ids.getFirst();
    }

    private static void verifyExistingOpeningStock(JdbcTemplate jdbcTemplate,
                                                   SeedData.OpeningStock opening,
                                                   BigDecimal expectedQuantity,
                                                   long partId,
                                                   long storekeeperId,
                                                   List<StockMovementRecord> existing) {
        if (existing.size() != 1) {
            throw new IllegalStateException("期初库存流水不唯一: part_code=" + opening.partCode()
                    + ", count=" + existing.size());
        }
        StockMovementRecord movement = existing.getFirst();
        boolean matches = movement.partId() == partId
                && "receive".equals(movement.type())
                && movement.quantity().compareTo(expectedQuantity) == 0
                && opening.note().equals(movement.note())
                && movement.operatorId() == storekeeperId
                && movement.workOrderId() == null
                && movement.reservationId() == null;
        if (!matches) {
            throw new IllegalStateException("期初库存流水与固定口径不匹配: part_code=" + opening.partCode()
                    + ", movement_id=" + movement.id()
                    + ", type=" + movement.type()
                    + ", quantity=" + movement.quantity()
                    + ", note=" + movement.note()
                    + ", operator_id=" + movement.operatorId()
                    + ", work_order_id=" + movement.workOrderId()
                    + ", reservation_id=" + movement.reservationId());
        }
        List<Map<String, Object>> audits = jdbcTemplate.queryForList(
                "select actor_id, actor_role, trace_id, ip, `after` from audit_log "
                        + "where action = 'spare_part.received' and object_type = 'spare_part' and object_id = ?",
                partId);
        int matchingAudits = 0;
        for (Map<String, Object> audit : audits) {
            if (matchesOpeningAudit(audit, opening, expectedQuantity, partId, storekeeperId, movement.id())) {
                matchingAudits++;
            }
        }
        if (matchingAudits != 1) {
            throw new IllegalStateException("期初库存审计缺失或与流水不匹配: part_code=" + opening.partCode()
                    + ", movement_id=" + movement.id() + ", matching_audits=" + matchingAudits);
        }
    }

    private static boolean matchesOpeningAudit(Map<String, Object> audit,
                                               SeedData.OpeningStock opening,
                                               BigDecimal expectedQuantity,
                                               long partId,
                                               long storekeeperId,
                                               long movementId) {
        Object actorIdValue = audit.get("actor_id");
        if (!(actorIdValue instanceof Number actorId) || actorId.longValue() != storekeeperId) {
            return false;
        }
        if (!"storekeeper".equals(audit.get("actor_role"))
                || audit.get("trace_id") != null || audit.get("ip") != null) {
            return false;
        }
        JsonNode after;
        try {
            after = JSON_MAPPER.readTree(jsonText(audit.get("after")));
        } catch (RuntimeException exception) {
            return false;
        }
        if (after == null || !after.isObject()) {
            return false;
        }
        JsonNode movementNode = after.get("movement_id");
        JsonNode partNode = after.get("part_id");
        JsonNode quantityNode = after.get("quantity");
        JsonNode noteNode = after.get("note");
        return movementNode != null && movementNode.isIntegralNumber()
                && movementNode.longValue() == movementId
                && partNode != null && partNode.isIntegralNumber()
                && partNode.longValue() == partId
                && quantityNode != null && quantityNode.isString()
                && expectedQuantity.toPlainString().equals(quantityNode.stringValue())
                && noteNode != null && noteNode.isString()
                && opening.note().equals(noteNode.stringValue());
    }

    private static String jsonText(Object raw) {
        if (raw instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return raw == null ? null : String.valueOf(raw);
    }

    private static final class SeedAuditRecorder implements AuditRecorder {

        private final AuditRecorder delegate;

        private SeedAuditRecorder(AuditRecorder delegate) {
            this.delegate = delegate;
        }

        @Override
        public void record(AuditEntry entry) {
            delegate.record(new AuditEntry(
                    entry.actorId(), entry.actorRole(), entry.action(), entry.objectType(), entry.objectId(),
                    decimalStrings(entry.before()), decimalStrings(entry.after()),
                    entry.traceId(), entry.ip(), entry.createdAt()));
        }

        private static Map<String, Object> decimalStrings(Map<String, Object> source) {
            if (source == null) {
                return null;
            }
            Map<String, Object> converted = new LinkedHashMap<>();
            source.forEach((key, value) ->
                    converted.put(key, value instanceof BigDecimal decimal ? decimal.toPlainString() : value));
            return converted;
        }
    }

    private static Long findUserId(Connection connection, String username) throws SQLException {
        String sql = "select id from `user` where username = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, username);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getLong(1) : null;
            }
        }
    }

    private static String randomQrToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
