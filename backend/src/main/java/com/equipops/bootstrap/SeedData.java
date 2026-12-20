package com.equipops.bootstrap;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Static reference data for the phase 1 base seed. Opening stock is created
 * through the normal receive path (stock_movement + audit) by DatabaseSeeder.
 */
public final class SeedData {

    private SeedData() {
    }

    public static final String EQUIPMENT_TYPE_CODE = "air_compressor";
    public static final String EQUIPMENT_TYPE_NAME = "空压机";
    public static final String OPENING_STOCK_NOTE = "期初库存";

    public record OpeningStock(String partCode, BigDecimal quantity, String note) {
    }

    public record Workshop(String code, String name) {
    }

    public record FaultType(String code, String name, String aliasesJson, String defaultPriority) {
    }

    public record User(String username, String displayName, String role, String workshop) {
    }

    public record Equipment(String assetCode, String name, String equipmentType, String workshop,
                            String location, String criticality, LocalDate commissionedOn) {
    }

    public record SparePart(String partCode, String name, String specification, String unit,
                            String warehouse, BigDecimal safetyStock, String currency, BigDecimal unitPrice) {
    }

    public static final List<Workshop> WORKSHOPS = List.of(
            new Workshop("workshop_1", "动力车间"),
            new Workshop("workshop_2", "机加车间"),
            new Workshop("workshop_3", "装配车间"));

    public static final List<FaultType> FAULT_TYPES = List.of(
            new FaultType("overheat", "排气温度高", "[\"E057\",\"高温\",\"排气温度高\"]", "urgent"),
            new FaultType("low_pressure", "排气压力低", "[\"E021\",\"低压\",\"排气压力低\"]", "high"),
            new FaultType("oil_leak", "润滑油泄漏", "[\"E045\",\"漏油\",\"渗油\"]", "high"),
            new FaultType("noise", "异常噪声", "[\"E034\",\"异响\",\"噪声\"]", "medium"),
            new FaultType("vibration", "振动异常", "[\"E058\",\"振动大\",\"振动异常\"]", "medium"),
            new FaultType("other", "其他", "[\"其他\",\"未知\"]", "medium"));

    public static final List<User> USERS = List.of(
            new User("operator1", "演示操作工", "operator", "workshop_1"),
            new User("technician1", "演示维修工", "technician", "workshop_1"),
            new User("supervisor1", "演示维修主管", "supervisor", null),
            new User("storekeeper1", "演示备件员", "storekeeper", null));

    public static final List<Equipment> EQUIPMENT = List.of(
            new Equipment("CP-01-001", "1号空压机", EQUIPMENT_TYPE_CODE, "workshop_1", "动力站房", "A", LocalDate.of(2024, 1, 15)),
            new Equipment("CP-01-002", "2号空压机", EQUIPMENT_TYPE_CODE, "workshop_1", "动力站房", "C", LocalDate.of(2024, 3, 10)),
            new Equipment("CP-01-003", "3号空压机", EQUIPMENT_TYPE_CODE, "workshop_1", "动力站房", "B", LocalDate.of(2024, 6, 1)),
            new Equipment("CP-01-004", "4号空压机", EQUIPMENT_TYPE_CODE, "workshop_1", "动力站房", "B", LocalDate.of(2024, 9, 20)),
            new Equipment("CP-02-001", "1号空压机", EQUIPMENT_TYPE_CODE, "workshop_2", "机加车间空压站", "B", LocalDate.of(2023, 5, 11)),
            new Equipment("CP-02-002", "2号空压机", EQUIPMENT_TYPE_CODE, "workshop_2", "机加车间空压站", "A", LocalDate.of(2023, 8, 22)),
            new Equipment("CP-02-003", "3号空压机", EQUIPMENT_TYPE_CODE, "workshop_2", "机加车间空压站", "C", LocalDate.of(2024, 2, 28)),
            new Equipment("CP-02-004", "4号空压机", EQUIPMENT_TYPE_CODE, "workshop_2", "机加车间空压站", "B", LocalDate.of(2024, 11, 5)),
            new Equipment("CP-03-001", "1号空压机", EQUIPMENT_TYPE_CODE, "workshop_3", "装配车间空压站", "C", LocalDate.of(2024, 4, 18)),
            new Equipment("CP-03-002", "2号空压机", EQUIPMENT_TYPE_CODE, "workshop_3", "装配车间空压站", "B", LocalDate.of(2024, 7, 9)),
            new Equipment("CP-03-003", "3号空压机", EQUIPMENT_TYPE_CODE, "workshop_3", "装配车间空压站", "A", LocalDate.of(2025, 1, 12)),
            new Equipment("CP-03-004", "4号空压机", EQUIPMENT_TYPE_CODE, "workshop_3", "装配车间空压站", "B", LocalDate.of(2025, 3, 3)));

    public static final List<SparePart> SPARE_PARTS = List.of(
            new SparePart("SP-OIL-001", "空压机油", "20L/桶", "桶", "备件库",
                    new BigDecimal("2.00"), "CNY", new BigDecimal("320.00")),
            new SparePart("SP-FILTER-001", "空气滤芯", "标准件", "个", "备件库",
                    new BigDecimal("2.00"), "CNY", new BigDecimal("120.00")));

    public static final List<OpeningStock> OPENING_STOCK = List.of(
            new OpeningStock("SP-OIL-001", new BigDecimal("3.00"), OPENING_STOCK_NOTE));
}
