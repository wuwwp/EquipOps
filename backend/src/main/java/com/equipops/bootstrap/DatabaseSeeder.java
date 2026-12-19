package com.equipops.bootstrap;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Base64;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import com.equipops.shared.security.PasswordPolicy;

/**
 * Idempotent base seed for phase 1. It only creates reference data and the
 * spare-part catalog; it never writes stock movements or opening stock.
 */
public final class DatabaseSeeder {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private DatabaseSeeder() {
    }

    public static void seed(Connection connection, String demoPassword) throws SQLException {
        if (!PasswordPolicy.isValid(demoPassword)) {
            throw new IllegalArgumentException(
                    "DEMO_PASSWORD must be at least 8 characters and contain both a letter and a digit");
        }
        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            seedWorkshops(connection);
            seedEquipmentType(connection);
            seedFaultTypes(connection);
            seedUsers(connection, demoPassword);
            seedEquipmentAndQrTokens(connection);
            seedSpareParts(connection);
            connection.commit();
        } catch (SQLException | RuntimeException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(originalAutoCommit);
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
        String selectSql = "select id from `user` where username = ?";
        String insertSql = "insert into `user` "
                + "(username, password_hash, display_name, role, workshop, enabled) values (?, ?, ?, ?, ?, 1)";
        String updateSql = "update `user` set display_name = ?, role = ?, workshop = ? where id = ?";

        try (PreparedStatement select = connection.prepareStatement(selectSql);
             PreparedStatement insert = connection.prepareStatement(insertSql);
             PreparedStatement update = connection.prepareStatement(updateSql)) {
            for (SeedData.User user : SeedData.USERS) {
                select.setString(1, user.username());
                Long existingId = null;
                try (ResultSet resultSet = select.executeQuery()) {
                    if (resultSet.next()) {
                        existingId = resultSet.getLong(1);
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
                    update.setString(1, user.displayName());
                    update.setString(2, user.role());
                    if (user.workshop() == null) {
                        update.setNull(3, Types.VARCHAR);
                    } else {
                        update.setString(3, user.workshop());
                    }
                    update.setLong(4, existingId);
                    update.executeUpdate();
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

    private static String randomQrToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
