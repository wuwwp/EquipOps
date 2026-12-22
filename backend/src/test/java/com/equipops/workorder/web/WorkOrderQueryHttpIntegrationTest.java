package com.equipops.workorder.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.intake.IntakeRepository.NewEquipmentEvent;
import com.equipops.intake.IntakeRepository.NewSourceEvent;
import com.equipops.permit.PermitRepository.NewPermitCheck;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.QueryIntegrationTestConfig;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-query-jwt-secret-at-least-32-bytes-long"
        })
@Import(QueryIntegrationTestConfig.class)
class WorkOrderQueryHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final Instant T1 = T0.plus(Duration.ofMinutes(5));
    private static final Instant T2 = T0.plus(Duration.ofMinutes(10));
    private static final Instant T3 = T0.plus(Duration.ofMinutes(15));
    private static final Instant T4 = T0.plus(Duration.ofMinutes(20));
    private static final Instant T5 = T0.plus(Duration.ofMinutes(25));
    private static final Instant T6 = T0.plus(Duration.ofMinutes(30));

    private static final long EQUIPMENT_W1_A = 100L;
    private static final long EQUIPMENT_W2_B = 200L;
    private static final long EQUIPMENT_W1_C = 300L;

    private static final long ORDER_RICH = 101L;
    private static final long ORDER_W2_NOISE = 102L;
    private static final long ORDER_W2_REPORTED_BY_OP1 = 103L;
    private static final long ORDER_TECH_REPORTED = 104L;
    private static final long ORDER_EMPTY = 105L;
    private static final long ORDER_CANCELLED = 106L;

    private static final Set<String> BASIC_FULL_FIELDS = Set.of(
            "id", "order_no", "equipment_id", "equipment_asset_code", "equipment_name", "workshop",
            "equipment_type", "status", "fault_type_code", "fault_type_name", "priority", "title",
            "description", "is_downtime", "reporter_id", "assigned_to", "assigned_by", "assigned_at",
            "accepted_at", "start_repair_at", "submit_acceptance_at", "first_submitted_at",
            "accepted_acceptance_at", "closed_at", "closed_by", "cancel_reason", "sla_class",
            "created_at", "updated_at");
    private static final Set<String> BASIC_STOREKEEPER_FIELDS = Set.of(
            "id", "order_no", "equipment_id", "equipment_asset_code", "status", "fault_type_code",
            "assigned_to", "created_at", "updated_at");
    private static final Set<String> SOURCE_EVENT_FULL_FIELDS = Set.of(
            "event_row_id", "work_order_id", "source_type", "source_event_id", "event_type", "event_time",
            "source_fault_code", "raw_fault_text", "dedup_review_status", "dedup_review_reason",
            "reviewed_by", "reviewed_at", "review_comment");
    private static final Set<String> SOURCE_EVENT_BRIEF_FIELDS = Set.of("source_type", "event_time");
    private static final Set<String> PERMIT_VERSION_FIELDS = Set.of(
            "id", "work_order_id", "version", "risk_level", "result", "evaluated_at", "created_by",
            "created_at", "checks");
    private static final Set<String> PERMIT_CHECK_FULL_FIELDS = Set.of(
            "id", "permit_id", "check_code", "check_type", "required", "status", "evidence",
            "submitted_by", "submitted_at", "reviewed_by", "reviewed_at", "review_comment",
            "created_at", "updated_at");
    private static final Set<String> PERMIT_CHECK_TECHNICIAN_FIELDS = Set.of(
            "id", "permit_id", "check_code", "check_type", "required", "status", "evidence",
            "submitted_by", "submitted_at", "reviewed_by", "reviewed_at", "created_at", "updated_at");
    private static final Set<String> PERMIT_SUMMARY_FIELDS = Set.of("version", "result", "evaluated_at");
    private static final Set<String> REPAIR_CYCLE_FIELDS = Set.of(
            "id", "work_order_id", "cycle_no", "started_at", "ended_at", "pause_seconds", "is_rework",
            "created_at", "repair_record");
    private static final Set<String> REPAIR_RECORD_FIELDS = Set.of(
            "id", "work_order_id", "repair_cycle_id", "cause", "measures", "test_result", "labor_hours",
            "submitted_by", "submitted_at", "created_at", "updated_at");
    private static final Set<String> ACCEPTANCE_RECORD_FIELDS = Set.of(
            "id", "work_order_id", "repair_cycle_id", "result", "comment", "rework_reason",
            "accepted_by", "accepted_at", "created_at");
    private static final Set<String> RESERVATION_FULL_FIELDS = Set.of(
            "id", "work_order_id", "part_id", "part_code", "name", "unit", "quantity",
            "issued_quantity", "released_quantity", "returned_quantity", "status", "created_by",
            "created_at", "updated_at", "unit_price", "currency");
    private static final Set<String> RESERVATION_TECHNICIAN_FIELDS = Set.of(
            "id", "work_order_id", "part_id", "part_code", "name", "unit", "quantity",
            "issued_quantity", "released_quantity", "returned_quantity", "status", "created_by",
            "created_at", "updated_at");
    private static final Set<String> RESERVATION_SUMMARY_FIELDS = Set.of(
            "id", "part_code", "name", "unit", "quantity", "issued_quantity", "returned_quantity",
            "released_quantity", "status");
    private static final Set<String> STOCK_MOVEMENT_FIELDS = Set.of(
            "id", "part_id", "work_order_id", "reservation_id", "type", "quantity", "operator_id",
            "note", "created_at");

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operator1Id;
    private long operator2Id;
    private long technician1Id;
    private long technician2Id;
    private long supervisorId;
    private long storekeeperId;
    private String operator1Token;
    private String operator2Token;
    private String technician1Token;
    private String technician2Token;
    private String supervisorToken;
    private String storekeeperToken;

    @BeforeEach
    void seedFixtures() {
        operator1Id = addUser("operator1", "一车间操作工", Role.OPERATOR, "workshop_1");
        operator2Id = addUser("operator2", "二车间操作工", Role.OPERATOR, "workshop_2");
        technician1Id = addUser("technician1", "维修工甲", Role.TECHNICIAN, "workshop_1");
        technician2Id = addUser("technician2", "维修工乙", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "备件员", Role.STOREKEEPER, null);
        operator1Token = token(operator1Id, "operator1", Role.OPERATOR, "workshop_1");
        operator2Token = token(operator2Id, "operator2", Role.OPERATOR, "workshop_2");
        technician1Token = token(technician1Id, "technician1", Role.TECHNICIAN, "workshop_1");
        technician2Token = token(technician2Id, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_W1_A, "CP-01-001", "1号空压机", "workshop_1", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_W2_B, "CP-02-001", "二车间1号空压机", "workshop_2", "B"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_W1_C, "CP-01-003", "3号空压机", "workshop_1", "C"));
        catalogRepository.addFaultType(faultType("overheat", "排气温度高", "urgent", "E057", "高温"), true);
        catalogRepository.addFaultType(faultType("noise", "异常噪声", "medium", "E034", "异响"), true);
        catalogRepository.addFaultType(faultType("oil_leak", "润滑油泄漏", "high", "E045", "漏油"), true);
        catalogRepository.addFaultType(faultType("low_pressure", "排气压力低", "high", "E021", "低压"), true);

        seedOrders();
        seedDetailBlocks();
        seedReservationsAndMovements();
    }

    @Test
    void listAppliesDefaultSortingPaginationAndRoleScopesWithSchemaValidation() throws Exception {
        HttpResponse<String> supervisorAll = get("/api/work-orders", supervisorToken);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", supervisorAll.body());
        Map<String, Object> supervisorBody = assertJson(supervisorAll, 200);
        assertThat(supervisorBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertFields(supervisorBody, "page", 1, "size", 20, "total", 6L);
        assertThat(ids(supervisorBody)).containsExactly(
                ORDER_CANCELLED, ORDER_EMPTY, ORDER_TECH_REPORTED,
                ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE, ORDER_RICH);
        assertThat(mapList(supervisorBody.get("items")))
                .allSatisfy(item -> assertThat(item.keySet()).isEqualTo(BASIC_FULL_FIELDS));

        HttpResponse<String> pageTwo = get("/api/work-orders?page=2&size=2", supervisorToken);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", pageTwo.body());
        Map<String, Object> pageTwoBody = assertJson(pageTwo, 200);
        assertFields(pageTwoBody, "page", 2, "size", 2, "total", 6L);
        assertThat(ids(pageTwoBody)).containsExactly(ORDER_TECH_REPORTED, ORDER_W2_REPORTED_BY_OP1);

        HttpResponse<String> beyond = get("/api/work-orders?page=99&size=2", supervisorToken);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", beyond.body());
        Map<String, Object> beyondBody = assertJson(beyond, 200);
        assertThat(ids(beyondBody)).isEmpty();
        assertFields(beyondBody, "total", 6L, "page", 99);

        assertListedIds(operator1Token, ORDER_CANCELLED, ORDER_EMPTY, ORDER_TECH_REPORTED,
                ORDER_W2_REPORTED_BY_OP1, ORDER_RICH);
        assertListedIds(operator2Token, ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE);
        assertListedIds(technician1Token, ORDER_TECH_REPORTED, ORDER_RICH);
        assertListedIds(technician2Token, ORDER_TECH_REPORTED, ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE);

        HttpResponse<String> storekeeper = get("/api/work-orders", storekeeperToken);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", storekeeper.body());
        Map<String, Object> storekeeperBody = assertJson(storekeeper, 200);
        assertThat(ids(storekeeperBody)).containsExactly(ORDER_W2_REPORTED_BY_OP1, ORDER_RICH);
        assertFields(storekeeperBody, "total", 2L);
        assertThat(mapList(storekeeperBody.get("items")))
                .allSatisfy(item -> assertThat(item.keySet()).isEqualTo(BASIC_STOREKEEPER_FIELDS));
    }

    @Test
    void listAppliesContractFiltersAndRejectsInvalidParameters() throws Exception {
        assertFilteredIds("status=assigned", ORDER_TECH_REPORTED, ORDER_W2_NOISE);
        assertFilteredIds("equipment_id=100", ORDER_TECH_REPORTED, ORDER_RICH);
        assertFilteredIds("equipment_id=300", ORDER_CANCELLED, ORDER_EMPTY);
        assertFilteredIds("assigned_to=" + technician2Id,
                ORDER_TECH_REPORTED, ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE);
        assertFilteredIds("assigned_to=" + technician1Id, ORDER_RICH);
        assertFilteredIds("fault_type_code=noise", ORDER_W2_NOISE);
        assertFilteredIds("fault_type_code=oil_leak", ORDER_CANCELLED, ORDER_TECH_REPORTED);
        assertFilteredIds("sla_class=A", ORDER_RICH);
        assertFilteredIds("sla_class=B", ORDER_TECH_REPORTED, ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE);
        assertFilteredIds("sla_class=C", ORDER_CANCELLED, ORDER_EMPTY);
        assertFilteredIds("status=assigned&assigned_to=" + technician2Id,
                ORDER_TECH_REPORTED, ORDER_W2_NOISE);
        assertFilteredIds("equipment_id=100&status=assigned", ORDER_TECH_REPORTED);

        HttpResponse<String> noMatch = get("/api/work-orders?fault_type_code=unknown_code", supervisorToken);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", noMatch.body());
        Map<String, Object> noMatchBody = assertJson(noMatch, 200);
        assertThat(ids(noMatchBody)).isEmpty();
        assertThat(((Number) noMatchBody.get("total")).longValue()).isZero();

        HttpResponse<String> maxSize = get("/api/work-orders?page=1&size=100", supervisorToken);
        assertFields(assertJson(maxSize, 200), "size", 100);

        List<String> invalidQueries = List.of(
                "status=bogus",
                "status=",
                "status=ASSIGNED",
                "sla_class=D",
                "sla_class=",
                "equipment_id=0",
                "equipment_id=-1",
                "equipment_id=abc",
                "equipment_id=",
                "equipment_id=1.5",
                "equipment_id=999999999999999999999",
                "assigned_to=0",
                "assigned_to=abc",
                "assigned_to=",
                "fault_type_code=",
                "page=0",
                "page=-1",
                "page=abc",
                "page=",
                "page=1.5",
                "page=99999999999",
                "size=0",
                "size=101",
                "size=-1",
                "size=abc",
                "size=",
                "page=1&page=2",
                "status=assigned&status=accepted",
                "overdue=true",
                "foo=bar");
        for (String query : invalidQueries) {
            assertError(get("/api/work-orders?" + query, supervisorToken), 400, "VALIDATION_ERROR");
        }
    }

    @Test
    void unauthorizedDetailPathAndDataScopeReturn401And404() throws Exception {
        assertError(get("/api/work-orders", null), 401, "AUTH_INVALID_CREDENTIALS");
        assertError(get("/api/work-orders/" + ORDER_RICH, null), 401, "AUTH_INVALID_CREDENTIALS");

        assertError(get("/api/work-orders/abc", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders/0", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders/-1", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders/99999", supervisorToken), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/" + ORDER_RICH + "?foo=1", supervisorToken), 400, "VALIDATION_ERROR");

        for (long visible : List.of(ORDER_RICH, ORDER_W2_REPORTED_BY_OP1, ORDER_TECH_REPORTED,
                ORDER_EMPTY, ORDER_CANCELLED)) {
            assertThat(get("/api/work-orders/" + visible, operator1Token).statusCode()).isEqualTo(200);
        }
        assertError(get("/api/work-orders/" + ORDER_W2_NOISE, operator1Token), 404, "NOT_FOUND");
        for (long visible : List.of(ORDER_W2_NOISE, ORDER_W2_REPORTED_BY_OP1)) {
            assertThat(get("/api/work-orders/" + visible, operator2Token).statusCode()).isEqualTo(200);
        }
        assertError(get("/api/work-orders/" + ORDER_RICH, operator2Token), 404, "NOT_FOUND");

        for (long visible : List.of(ORDER_RICH, ORDER_TECH_REPORTED)) {
            assertThat(get("/api/work-orders/" + visible, technician1Token).statusCode()).isEqualTo(200);
        }
        for (long hidden : List.of(ORDER_W2_NOISE, ORDER_W2_REPORTED_BY_OP1, ORDER_EMPTY, ORDER_CANCELLED)) {
            assertError(get("/api/work-orders/" + hidden, technician1Token), 404, "NOT_FOUND");
        }
        for (long visible : List.of(ORDER_W2_NOISE, ORDER_W2_REPORTED_BY_OP1, ORDER_TECH_REPORTED)) {
            assertThat(get("/api/work-orders/" + visible, technician2Token).statusCode()).isEqualTo(200);
        }
        assertError(get("/api/work-orders/" + ORDER_RICH, technician2Token), 404, "NOT_FOUND");

        assertThat(get("/api/work-orders/" + ORDER_RICH, storekeeperToken).statusCode()).isEqualTo(200);
        assertThat(get("/api/work-orders/" + ORDER_W2_REPORTED_BY_OP1, storekeeperToken).statusCode())
                .isEqualTo(200);
        assertError(get("/api/work-orders/" + ORDER_EMPTY, storekeeperToken), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/" + ORDER_TECH_REPORTED, storekeeperToken), 404, "NOT_FOUND");
    }

    @Test
    void supervisorDetailReturnsAllFrozenBlocksAndValidatesSchema() throws Exception {
        HttpResponse<String> response = get("/api/work-orders/" + ORDER_RICH, supervisorToken);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", response.body());
        Map<String, Object> body = assertJson(response, 200);
        assertThat(body.keySet()).isEqualTo(with(
                BASIC_FULL_FIELDS, "source_events", "safety_permits", "repair_cycles",
                "acceptance_records", "reservations"));
        assertNoPostPhaseFields(body);
        assertFields(body,
                "id", ORDER_RICH, "order_no", "WO-20261217-0101",
                "equipment_id", EQUIPMENT_W1_A, "equipment_asset_code", "CP-01-001",
                "equipment_name", "1号空压机", "workshop", "workshop_1",
                "equipment_type", "air_compressor", "status", "completed",
                "fault_type_code", "overheat", "fault_type_name", "排气温度高",
                "priority", "urgent", "title", "CP-01-001 排气温度高",
                "description", "设备高温", "is_downtime", true,
                "reporter_id", operator1Id, "assigned_to", technician1Id,
                "assigned_by", supervisorId, "assigned_at", T1.toString(),
                "accepted_at", T2.toString(), "start_repair_at", T3.toString(),
                "submit_acceptance_at", T4.toString(), "first_submitted_at", T4.toString(),
                "accepted_acceptance_at", T5.toString(), "closed_at", T6.toString(),
                "closed_by", supervisorId, "cancel_reason", null,
                "sla_class", "A", "created_at", T0.toString(),
                "updated_at", T6.toString());

        List<Map<String, Object>> sourceEvents = mapList(body.get("source_events"));
        assertThat(sourceEvents).hasSize(2);
        assertThat(sourceEvents).allSatisfy(event ->
                assertThat(event.keySet()).isEqualTo(SOURCE_EVENT_FULL_FIELDS));
        Map<String, Object> manualEvent = sourceEvents.get(0);
        assertFields(manualEvent,
                "work_order_id", ORDER_RICH, "source_type", "manual_report",
                "source_event_id", "11111111-1111-4111-8111-111111111111",
                "event_type", "report", "event_time", T0.toString(),
                "source_fault_code", null, "raw_fault_text", "设备高温",
                "dedup_review_status", "none", "dedup_review_reason", null,
                "reviewed_by", null, "reviewed_at", null, "review_comment", null);
        Map<String, Object> alarmEvent = sourceEvents.get(1);
        assertFields(alarmEvent,
                "source_type", "alarm", "event_type", "alarm",
                "event_time", T0.plusSeconds(300).toString(), "source_fault_code", "E057",
                "raw_fault_text", "高温报警", "dedup_review_status", "resolved_merged",
                "dedup_review_reason", "over_300s", "reviewed_by", supervisorId,
                "reviewed_at", T0.plusSeconds(600).toString(), "review_comment", "确认并入");

        List<Map<String, Object>> permits = mapList(body.get("safety_permits"));
        assertThat(permits).hasSize(2);
        assertThat(permits).allSatisfy(permit ->
                assertThat(permit.keySet()).isEqualTo(PERMIT_VERSION_FIELDS));
        assertFields(permits.get(0), "version", 1, "result", "HOLD");
        assertFields(permits.get(1), "version", 2, "result", "RELEASE");
        List<Map<String, Object>> checks = mapList(permits.get(1).get("checks"));
        assertThat(checks).hasSize(2);
        assertThat(checks).allSatisfy(check ->
                assertThat(check.keySet()).isEqualTo(PERMIT_CHECK_FULL_FIELDS));
        Map<String, Object> approvalCheck = checks.stream()
                .filter(check -> "shutdown_window".equals(check.get("check_code")))
                .findFirst().orElseThrow();
        assertFields(approvalCheck, "check_type", "approval", "status", "approved",
                "review_comment", "批准停机窗口", "reviewed_by", supervisorId);

        List<Map<String, Object>> cycles = mapList(body.get("repair_cycles"));
        assertThat(cycles).hasSize(2);
        assertThat(cycles).allSatisfy(cycle ->
                assertThat(cycle.keySet()).isEqualTo(REPAIR_CYCLE_FIELDS));
        Map<String, Object> firstCycle = cycles.get(0);
        assertFields(firstCycle,
                "cycle_no", 1, "started_at", T3.toString(), "ended_at", T4.toString(),
                "pause_seconds", 120L, "is_rework", false);
        Map<String, Object> repairRecord = map(firstCycle.get("repair_record"));
        assertThat(repairRecord.keySet()).isEqualTo(REPAIR_RECORD_FIELDS);
        assertFields(repairRecord,
                "cause", "轴承过热", "measures", "更换润滑脂",
                "test_result", "温度恢复正常", "labor_hours", "2.50",
                "submitted_by", technician1Id);
        Map<String, Object> secondCycle = cycles.get(1);
        assertFields(secondCycle, "cycle_no", 2, "is_rework", true);
        assertThat(secondCycle).containsKey("repair_record");
        assertThat(secondCycle.get("repair_record")).isNull();

        List<Map<String, Object>> acceptances = mapList(body.get("acceptance_records"));
        assertThat(acceptances).hasSize(2);
        assertThat(acceptances).allSatisfy(acceptance ->
                assertThat(acceptance.keySet()).isEqualTo(ACCEPTANCE_RECORD_FIELDS));
        assertFields(acceptances.get(0),
                "result", "rejected", "comment", "仍有异响", "rework_reason", "复检仍有异响",
                "accepted_by", operator1Id, "accepted_at", T4.toString());
        assertFields(acceptances.get(1),
                "result", "passed", "comment", "合格", "rework_reason", null);

        List<Map<String, Object>> reservations = mapList(body.get("reservations"));
        assertThat(reservations).hasSize(2);
        assertThat(reservations).allSatisfy(reservation ->
                assertThat(reservation.keySet()).isEqualTo(RESERVATION_FULL_FIELDS));
        Map<String, Object> priceReservation = reservations.get(0);
        assertFields(priceReservation,
                "part_code", "SP-SEAL-001", "name", "密封圈", "unit", "件",
                "quantity", "5.00", "issued_quantity", "2.00",
                "released_quantity", "1.00", "returned_quantity", "1.00",
                "status", "partially_issued", "unit_price", "12.50",
                "currency", "CNY", "created_by", technician1Id);
        Map<String, Object> nullPriceReservation = reservations.get(1);
        assertFields(nullPriceReservation,
                "part_code", "SP-PIPE-002", "quantity", "1.00",
                "unit_price", null, "currency", null);
    }

    @Test
    void operatorDetailTrimsBlocksToFrozenSummaryProjection() throws Exception {
        HttpResponse<String> response = get("/api/work-orders/" + ORDER_RICH, operator1Token);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", response.body());
        Map<String, Object> body = assertJson(response, 200);
        assertThat(body.keySet()).isEqualTo(with(
                BASIC_FULL_FIELDS, "source_events", "safety_permits",
                "acceptance_records", "reservations"));
        assertThat(body).doesNotContainKey("repair_cycles");
        assertNoPostPhaseFields(body);

        List<Map<String, Object>> sourceEvents = mapList(body.get("source_events"));
        assertThat(sourceEvents).hasSize(2);
        assertThat(sourceEvents).allSatisfy(event ->
                assertThat(event.keySet()).isEqualTo(SOURCE_EVENT_BRIEF_FIELDS));
        assertFields(sourceEvents.get(0),
                "source_type", "manual_report", "event_time", T0.toString());
        assertFields(sourceEvents.get(1),
                "source_type", "alarm", "event_time", T0.plusSeconds(300).toString());

        List<Map<String, Object>> permits = mapList(body.get("safety_permits"));
        assertThat(permits).hasSize(1);
        assertThat(permits.get(0).keySet()).isEqualTo(PERMIT_SUMMARY_FIELDS);
        assertFields(permits.get(0),
                "version", 2, "result", "RELEASE", "evaluated_at", T3.toString());
        assertThat(response.body()).doesNotContain("evidence", "review_comment", "check_code", "checks");

        List<Map<String, Object>> acceptances = mapList(body.get("acceptance_records"));
        assertThat(acceptances).hasSize(2);
        assertThat(acceptances).allSatisfy(acceptance ->
                assertThat(acceptance.keySet()).isEqualTo(ACCEPTANCE_RECORD_FIELDS));

        List<Map<String, Object>> reservations = mapList(body.get("reservations"));
        assertThat(reservations).hasSize(2);
        assertThat(reservations).allSatisfy(reservation ->
                assertThat(reservation.keySet()).isEqualTo(RESERVATION_SUMMARY_FIELDS));
        assertFields(reservations.get(0),
                "part_code", "SP-SEAL-001", "quantity", "5.00", "status", "partially_issued");
        assertThat(response.body()).doesNotContain("unit_price", "currency", "12.50", "created_by");
    }

    @Test
    void technicianDetailTrimsPermitReviewCommentsAndPrices() throws Exception {
        HttpResponse<String> response = get("/api/work-orders/" + ORDER_RICH, technician1Token);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", response.body());
        Map<String, Object> body = assertJson(response, 200);
        assertThat(body.keySet()).isEqualTo(with(
                BASIC_FULL_FIELDS, "source_events", "safety_permits", "repair_cycles",
                "acceptance_records", "reservations"));
        assertNoPostPhaseFields(body);

        List<Map<String, Object>> permits = mapList(body.get("safety_permits"));
        assertThat(permits).hasSize(2);
        for (Map<String, Object> permit : permits) {
            assertThat(permit.keySet()).isEqualTo(PERMIT_VERSION_FIELDS);
            for (Map<String, Object> check : mapList(permit.get("checks"))) {
                assertThat(check.keySet()).isEqualTo(PERMIT_CHECK_TECHNICIAN_FIELDS);
                assertThat(check).doesNotContainKey("review_comment");
            }
        }
        Map<String, Object> approvalCheck = mapList(permits.get(1).get("checks")).stream()
                .filter(check -> "shutdown_window".equals(check.get("check_code")))
                .findFirst().orElseThrow();
        assertFields(approvalCheck, "status", "approved", "reviewed_by", supervisorId);
        assertThat(response.body()).doesNotContain("同意", "批准停机窗口");
        assertThat(jsonMapper.writeValueAsString(permits)).doesNotContain("review_comment");

        List<Map<String, Object>> cycles = mapList(body.get("repair_cycles"));
        assertThat(cycles).hasSize(2);
        assertThat(cycles.get(0).get("repair_record")).isNotNull();
        assertThat(cycles.get(1).get("repair_record")).isNull();
        assertThat(mapList(body.get("acceptance_records"))).hasSize(2);

        List<Map<String, Object>> reservations = mapList(body.get("reservations"));
        assertThat(reservations).hasSize(2);
        for (Map<String, Object> reservation : reservations) {
            assertThat(reservation.keySet()).isEqualTo(RESERVATION_TECHNICIAN_FIELDS);
            assertThat(reservation).doesNotContainKeys("unit_price", "currency");
        }
        assertThat(response.body()).doesNotContain("unit_price", "currency", "12.50");

        HttpResponse<String> ownReported = get("/api/work-orders/" + ORDER_TECH_REPORTED, technician1Token);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", ownReported.body());
        assertFields(assertJson(ownReported, 200),
                "reporter_id", technician1Id,
                "assigned_to", technician2Id,
                "description", "发现漏油");
    }

    @Test
    void storekeeperDetailReturnsBasicSubsetAndFullReservationsOnly() throws Exception {
        HttpResponse<String> response = get("/api/work-orders/" + ORDER_RICH, storekeeperToken);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", response.body());
        Map<String, Object> body = assertJson(response, 200);
        assertThat(body.keySet()).isEqualTo(with(BASIC_STOREKEEPER_FIELDS, "reservations"));
        assertNoPostPhaseFields(body);
        assertThat(body).doesNotContainKeys("description", "title", "reporter_id", "priority",
                "source_events", "safety_permits", "repair_cycles", "acceptance_records");
        List<Map<String, Object>> reservations = mapList(body.get("reservations"));
        assertThat(reservations).hasSize(2);
        assertThat(reservations).allSatisfy(reservation ->
                assertThat(reservation.keySet()).isEqualTo(RESERVATION_FULL_FIELDS));
        assertFields(reservations.get(0), "unit_price", "12.50", "currency", "CNY");
        assertThat(reservations.get(1).get("unit_price")).isNull();

        HttpResponse<String> movementLinked = get(
                "/api/work-orders/" + ORDER_W2_REPORTED_BY_OP1, storekeeperToken);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", movementLinked.body());
        Map<String, Object> movementLinkedBody = assertJson(movementLinked, 200);
        assertThat(movementLinkedBody.keySet())
                .isEqualTo(with(BASIC_STOREKEEPER_FIELDS, "reservations"));
        assertThat(mapList(movementLinkedBody.get("reservations"))).isEmpty();
        assertThat(movementLinkedBody).doesNotContainKeys(
                "source_events", "safety_permits", "repair_cycles", "acceptance_records");
    }

    @Test
    void detailHandlesEmptyBlocksNullFieldsAndCancellationReason() throws Exception {
        HttpResponse<String> supervisorEmpty = get("/api/work-orders/" + ORDER_W2_NOISE, supervisorToken);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", supervisorEmpty.body());
        Map<String, Object> body = assertJson(supervisorEmpty, 200);
        assertFields(body,
                "description", null,
                "accepted_at", null,
                "start_repair_at", null,
                "submit_acceptance_at", null,
                "first_submitted_at", null,
                "accepted_acceptance_at", null,
                "closed_at", null,
                "closed_by", null,
                "cancel_reason", null,
                "assigned_to", technician2Id);
        assertThat(mapList(body.get("source_events"))).isEmpty();
        assertThat(mapList(body.get("safety_permits"))).isEmpty();
        assertThat(mapList(body.get("repair_cycles"))).isEmpty();
        assertThat(mapList(body.get("acceptance_records"))).isEmpty();
        assertThat(mapList(body.get("reservations"))).isEmpty();

        HttpResponse<String> operatorEmpty = get("/api/work-orders/" + ORDER_EMPTY, operator1Token);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", operatorEmpty.body());
        Map<String, Object> operatorBody = assertJson(operatorEmpty, 200);
        assertFields(operatorBody,
                "status", "pending_dispatch",
                "assigned_to", null,
                "assigned_by", null,
                "assigned_at", null,
                "reporter_id", operator1Id);
        assertThat(mapList(operatorBody.get("source_events"))).isEmpty();
        assertThat(mapList(operatorBody.get("safety_permits"))).isEmpty();
        assertThat(mapList(operatorBody.get("acceptance_records"))).isEmpty();
        assertThat(mapList(operatorBody.get("reservations"))).isEmpty();
        assertThat(operatorBody).doesNotContainKey("repair_cycles");

        HttpResponse<String> cancelled = get("/api/work-orders/" + ORDER_CANCELLED, operator1Token);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", cancelled.body());
        assertFields(assertJson(cancelled, 200),
                "status", "cancelled", "cancel_reason", "报修信息有误");
    }

    @Test
    void subresourceProjectionsFollowRoleMatrixAndDataScope() throws Exception {
        String permitsPath = "/api/work-orders/" + ORDER_RICH + "/safety-permits";
        assertError(get(permitsPath, null), 401, "AUTH_INVALID_CREDENTIALS");
        assertError(get(permitsPath, storekeeperToken), 403, "FORBIDDEN");
        assertError(get(permitsPath, operator2Token), 404, "NOT_FOUND");
        assertError(get(permitsPath, technician2Token), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/99999/safety-permits", supervisorToken), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/0/safety-permits", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders/abc/safety-permits", supervisorToken), 400, "VALIDATION_ERROR");

        HttpResponse<String> operatorPermits = get(permitsPath, operator1Token);
        OpenApiSchemaValidator.validate("SafetyPermitSummaryResponse", operatorPermits.body());
        Map<String, Object> operatorPermitsBody = assertJson(operatorPermits, 200);
        assertThat(operatorPermitsBody.keySet()).containsExactlyInAnyOrder("latest_version", "current");
        assertFields(operatorPermitsBody, "latest_version", 2);
        assertThat(map(operatorPermitsBody.get("current")).keySet()).isEqualTo(PERMIT_SUMMARY_FIELDS);
        assertThat(operatorPermits.body()).doesNotContain("evidence", "checks", "review_comment");

        HttpResponse<String> technicianPermits = get(permitsPath, technician1Token);
        OpenApiSchemaValidator.validate("SafetyPermitHistoryTechnicianResponse", technicianPermits.body());
        Map<String, Object> technicianPermitsBody = assertJson(technicianPermits, 200);
        assertThat(technicianPermitsBody.keySet()).containsExactlyInAnyOrder("latest_version", "permits");
        List<Map<String, Object>> technicianPermitVersions = mapList(technicianPermitsBody.get("permits"));
        assertThat(technicianPermitVersions).hasSize(2);
        for (Map<String, Object> permit : technicianPermitVersions) {
            assertThat(permit.keySet()).isEqualTo(PERMIT_VERSION_FIELDS);
            for (Map<String, Object> check : mapList(permit.get("checks"))) {
                assertThat(check.keySet()).isEqualTo(PERMIT_CHECK_TECHNICIAN_FIELDS);
            }
        }
        assertThat(technicianPermits.body()).doesNotContain("review_comment", "批准停机窗口");

        HttpResponse<String> supervisorPermits = get(permitsPath, supervisorToken);
        OpenApiSchemaValidator.validate("SafetyPermitHistoryFullResponse", supervisorPermits.body());
        Map<String, Object> supervisorPermitsBody = assertJson(supervisorPermits, 200);
        assertThat(mapList(supervisorPermitsBody.get("permits"))).hasSize(2);
        assertThat(supervisorPermits.body()).contains("review_comment", "批准停机窗口");

        HttpResponse<String> emptyOperatorPermits = get(
                "/api/work-orders/" + ORDER_W2_NOISE + "/safety-permits", operator2Token);
        OpenApiSchemaValidator.validate("SafetyPermitSummaryResponse", emptyOperatorPermits.body());
        Map<String, Object> emptyOperatorBody = assertJson(emptyOperatorPermits, 200);
        assertThat(emptyOperatorBody.get("latest_version")).isEqualTo(0);
        assertThat(emptyOperatorBody.get("current")).isNull();
        HttpResponse<String> emptySupervisorPermits = get(
                "/api/work-orders/" + ORDER_W2_NOISE + "/safety-permits", supervisorToken);
        OpenApiSchemaValidator.validate("SafetyPermitHistoryFullResponse", emptySupervisorPermits.body());
        assertThat(mapList(assertJson(emptySupervisorPermits, 200).get("permits"))).isEmpty();

        String reservationsPath = "/api/work-orders/" + ORDER_RICH + "/reservations";
        assertError(get(reservationsPath, null), 401, "AUTH_INVALID_CREDENTIALS");
        assertError(get(reservationsPath, operator2Token), 404, "NOT_FOUND");
        assertError(get(reservationsPath, technician2Token), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/99999/reservations", supervisorToken), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/0/reservations", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders/abc/reservations", supervisorToken), 400, "VALIDATION_ERROR");

        HttpResponse<String> operatorReservations = get(reservationsPath, operator1Token);
        OpenApiSchemaValidator.validate("ReservationListResponse", operatorReservations.body());
        Map<String, Object> operatorReservationsBody = assertJson(operatorReservations, 200);
        assertThat(operatorReservationsBody.keySet()).containsExactly("reservations");
        List<Map<String, Object>> operatorReservationItems = mapList(
                operatorReservationsBody.get("reservations"));
        assertThat(operatorReservationItems).hasSize(2);
        assertThat(operatorReservationItems).allSatisfy(reservation ->
                assertThat(reservation.keySet()).isEqualTo(RESERVATION_SUMMARY_FIELDS));
        assertThat(operatorReservations.body()).doesNotContain(
                "movements", "unit_price", "currency", "12.50");

        HttpResponse<String> technicianReservations = get(reservationsPath, technician1Token);
        OpenApiSchemaValidator.validate("ReservationListResponse", technicianReservations.body());
        Map<String, Object> technicianReservationsBody = assertJson(technicianReservations, 200);
        assertThat(technicianReservationsBody.keySet())
                .containsExactlyInAnyOrder("reservations", "movements");
        for (Map<String, Object> reservation : mapList(technicianReservationsBody.get("reservations"))) {
            assertThat(reservation.keySet()).isEqualTo(RESERVATION_TECHNICIAN_FIELDS);
        }
        List<Map<String, Object>> techMovements = mapList(technicianReservationsBody.get("movements"));
        assertThat(techMovements).hasSize(1);
        assertThat(techMovements.get(0).keySet()).isEqualTo(STOCK_MOVEMENT_FIELDS);
        assertFields(techMovements.get(0), "type", "issue", "quantity", "2.00");
        assertThat(technicianReservations.body()).doesNotContain("unit_price", "currency", "12.50");

        for (HttpResponse<String> fullResponse : List.of(
                get(reservationsPath, supervisorToken),
                get(reservationsPath, storekeeperToken))) {
            OpenApiSchemaValidator.validate("ReservationListResponse", fullResponse.body());
            Map<String, Object> fullBody = assertJson(fullResponse, 200);
            assertThat(fullBody.keySet()).containsExactlyInAnyOrder("reservations", "movements");
            Map<String, Object> firstReservation = mapList(fullBody.get("reservations")).get(0);
            assertThat(firstReservation.keySet()).isEqualTo(RESERVATION_FULL_FIELDS);
            assertFields(firstReservation, "unit_price", "12.50", "currency", "CNY");
            assertThat(mapList(fullBody.get("movements"))).hasSize(1);
        }

        assertError(get("/api/work-orders/" + ORDER_EMPTY + "/reservations", storekeeperToken),
                404, "NOT_FOUND");
        HttpResponse<String> movementOnly = get(
                "/api/work-orders/" + ORDER_W2_REPORTED_BY_OP1 + "/reservations", storekeeperToken);
        OpenApiSchemaValidator.validate("ReservationListResponse", movementOnly.body());
        Map<String, Object> movementOnlyBody = assertJson(movementOnly, 200);
        assertThat(mapList(movementOnlyBody.get("reservations"))).isEmpty();
        assertThat(mapList(movementOnlyBody.get("movements"))).hasSize(1);
    }

    private void seedOrders() {
        seedOrder(ORDER_RICH, "WO-20261217-0101", EQUIPMENT_W1_A, "overheat", "A", "urgent",
                "completed", "CP-01-001 排气温度高", "设备高温", true, operator1Id, T0);
        workOrderRepository.seedFullActionState(ORDER_RICH, technician1Id, supervisorId,
                T1, T2, T3, T4, T4, T5, T6, supervisorId, T6);

        seedOrder(ORDER_W2_NOISE, "WO-20261217-0102", EQUIPMENT_W2_B, "noise", "B", "medium",
                "assigned", "CP-02-001 异常噪声", null, false, operator2Id, T0.plusSeconds(3600));
        workOrderRepository.seedFullActionState(ORDER_W2_NOISE, technician2Id, supervisorId,
                T0.plusSeconds(3600), null, null, null, null, null, null, null,
                T0.plusSeconds(3600));

        seedOrder(ORDER_W2_REPORTED_BY_OP1, "WO-20261217-0103", EQUIPMENT_W2_B, "overheat", "B",
                "urgent", "accepted", "CP-02-001 排气温度高", "二车间高温", true, operator1Id,
                T0.plusSeconds(7200));
        workOrderRepository.seedFullActionState(ORDER_W2_REPORTED_BY_OP1, technician2Id, supervisorId,
                T0.plusSeconds(7200), T0.plusSeconds(7500), null, null, null, null, null, null,
                T0.plusSeconds(7500));

        seedOrder(ORDER_TECH_REPORTED, "WO-20261217-0104", EQUIPMENT_W1_A, "oil_leak", "B", "high",
                "assigned", "CP-01-001 润滑油泄漏", "发现漏油", false, technician1Id,
                T0.plusSeconds(10800));
        workOrderRepository.seedFullActionState(ORDER_TECH_REPORTED, technician2Id, supervisorId,
                T0.plusSeconds(10800), null, null, null, null, null, null, null,
                T0.plusSeconds(10800));

        seedOrder(ORDER_EMPTY, "WO-20261217-0105", EQUIPMENT_W1_C, "low_pressure", "C", "high",
                "pending_dispatch", "CP-01-003 排气压力低", "压力不足", false, operator1Id,
                T0.plusSeconds(14400));

        seedOrder(ORDER_CANCELLED, "WO-20261217-0106", EQUIPMENT_W1_C, "oil_leak", "C", "high",
                "cancelled", "CP-01-003 润滑油泄漏", "误报", false, operator1Id,
                T0.plusSeconds(14400));
        workOrderRepository.seedCancelReason(ORDER_CANCELLED, "报修信息有误");

        inventoryRepository.addWorkOrderScope(ORDER_RICH, technician1Id, operator1Id, EQUIPMENT_W1_A, "workshop_1");
        inventoryRepository.addWorkOrderScope(ORDER_W2_NOISE, technician2Id, operator2Id, EQUIPMENT_W2_B, "workshop_2");
        inventoryRepository.addWorkOrderScope(ORDER_W2_REPORTED_BY_OP1, technician2Id, operator1Id,
                EQUIPMENT_W2_B, "workshop_2");
        inventoryRepository.addWorkOrderScope(ORDER_TECH_REPORTED, technician2Id, technician1Id,
                EQUIPMENT_W1_A, "workshop_1");
        inventoryRepository.addWorkOrderScope(ORDER_EMPTY, null, operator1Id, EQUIPMENT_W1_C, "workshop_1");
        inventoryRepository.addWorkOrderScope(ORDER_CANCELLED, null, operator1Id, EQUIPMENT_W1_C, "workshop_1");
    }

    private void seedDetailBlocks() {
        String manualUuid = "11111111-1111-4111-8111-111111111111";
        long manualEvent = intakeRepository.insertEquipmentEvent(new NewEquipmentEvent(
                EQUIPMENT_W1_A, "manual_report", manualUuid, "report", T0,
                "{\"description\":\"设备高温\",\"fault_type_code\":\"overheat\"}",
                "a".repeat(64), T0, T0));
        intakeRepository.insertSourceEvent(new NewSourceEvent(
                ORDER_RICH, manualEvent, "manual_report", manualUuid, "report", T0,
                "a".repeat(64), "none", null, T0));

        String alarmUuid = "22222222-2222-4222-8222-222222222222";
        long alarmEvent = intakeRepository.insertEquipmentEvent(new NewEquipmentEvent(
                EQUIPMENT_W1_A, "alarm", alarmUuid, "alarm", T0.plusSeconds(300),
                "{\"alarm_code\":\"E057\",\"raw_fault_text\":\"高温报警\"}",
                "b".repeat(64), T0, T0));
        long alarmRow = intakeRepository.insertSourceEvent(new NewSourceEvent(
                ORDER_RICH, alarmEvent, "alarm", alarmUuid, "alarm", T0.plusSeconds(300),
                "b".repeat(64), "pending", "over_300s", T0));
        intakeRepository.markSourceEventReviewed(
                alarmRow, "resolved_merged", supervisorId, T0.plusSeconds(600), "确认并入");

        long permitV1 = permitRepository.insertPermit(ORDER_RICH, 1, "full", "HOLD", T2, technician1Id, T2);
        permitRepository.insertPermitCheck(permitV1, new NewPermitCheck(
                "loto", "blocking", true, "satisfied", "已挂牌", technician1Id, T2,
                null, null, null, T2, T2));
        permitRepository.insertPermitCheck(permitV1, new NewPermitCheck(
                "shutdown_window", "approval", true, "pending", null, null, null,
                null, null, null, T2, T2));
        long permitV2 = permitRepository.insertPermit(ORDER_RICH, 2, "full", "RELEASE", T3, supervisorId, T3);
        permitRepository.insertPermitCheck(permitV2, new NewPermitCheck(
                "loto", "blocking", true, "satisfied", "已挂牌", technician1Id, T2,
                supervisorId, T3, "同意", T3, T3));
        permitRepository.insertPermitCheck(permitV2, new NewPermitCheck(
                "shutdown_window", "approval", true, "approved", null, null, null,
                supervisorId, T3, "批准停机窗口", T3, T3));

        repairRepository.seedCycle(1L, ORDER_RICH, 1, T3, T4, 120L, false, T3);
        repairRepository.insertRepairRecord(ORDER_RICH, 1L, "轴承过热", "更换润滑脂", "温度恢复正常",
                new BigDecimal("2.50"), technician1Id, T4, T4, T4);
        repairRepository.seedCycle(2L, ORDER_RICH, 2, T4, T5, 0L, true, T4);
        repairRepository.insertAcceptanceRecord(ORDER_RICH, 1L, "rejected", "仍有异响",
                "复检仍有异响", operator1Id, T4, T4);
        repairRepository.insertAcceptanceRecord(ORDER_RICH, 2L, "passed", "合格",
                null, operator1Id, T5, T5);
    }

    private void seedReservationsAndMovements() {
        long sealPartId = inventoryRepository.addSparePart(
                "SP-SEAL-001", "密封圈", "件", new BigDecimal("10.00"), new BigDecimal("1.00"),
                "CNY", new BigDecimal("12.50"), T0, T0);
        long pipePartId = inventoryRepository.addSparePart(
                "SP-PIPE-002", "软管", "根", new BigDecimal("5.00"), BigDecimal.ZERO,
                null, null, T0, T0);
        long reservationId = inventoryRepository.insertReservation(
                ORDER_RICH, sealPartId, new BigDecimal("5.00"), technician1Id, T2, T2);
        inventoryRepository.setReservationProgress(reservationId, new BigDecimal("2.00"),
                new BigDecimal("1.00"), new BigDecimal("1.00"), "partially_issued", T4);
        inventoryRepository.insertReservation(
                ORDER_RICH, pipePartId, new BigDecimal("1.00"), technician1Id, T2, T2);
        inventoryRepository.insertStockMovement(sealPartId, ORDER_RICH, reservationId, "issue",
                new BigDecimal("2.00"), storekeeperId, "发料", T3);
        inventoryRepository.insertStockMovement(sealPartId, ORDER_W2_REPORTED_BY_OP1, null, "issue",
                new BigDecimal("1.00"), storekeeperId, "无预占流水", T3);
    }

    private void seedOrder(long id, String orderNo, long equipmentId, String faultTypeCode,
                           String slaClass, String priority, String status, String title,
                           String description, boolean isDowntime, Long reporterId, Instant createdAt) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, orderNo, equipmentId, "air_compressor", slaClass, "manual_report",
                faultTypeCode, null, priority, status, title, description, isDowntime,
                reporterId, createdAt));
    }

    @Override
    protected EquipmentRecord equipment(long id, String assetCode, String name, String workshop,
                                        String criticality) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", workshop, "站房", criticality,
                "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    @Override
    protected Map<String, Object> assertError(HttpResponse<String> response, int expectedStatus,
                                              String expectedCode) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expectedStatus);
        OpenApiSchemaValidator.validate("ErrorResponse", response.body());
        Map<String, Object> body = json(response);
        assertThat(body.get("code")).isEqualTo(expectedCode);
        return body;
    }

    private Map<String, Object> assertJson(HttpResponse<String> response, int expectedStatus) {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        return json(response);
    }

    private void assertListedIds(String bearerToken, Long... expectedIds) throws Exception {
        HttpResponse<String> response = get("/api/work-orders", bearerToken);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", response.body());
        assertThat(ids(assertJson(response, 200))).containsExactly(expectedIds);
    }

    private void assertFilteredIds(String query, Long... expectedIds) throws Exception {
        assertThat(ids(json(get("/api/work-orders?" + query, supervisorToken))))
                .containsExactly(expectedIds);
    }

    private List<Long> ids(Map<String, Object> pageBody) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> item : mapList(pageBody.get("items"))) {
            ids.add(((Number) item.get("id")).longValue());
        }
        return ids;
    }

    private static Set<String> with(Set<String> base, String... extra) {
        java.util.Set<String> result = new java.util.HashSet<>(base);
        result.addAll(List.of(extra));
        return result;
    }

    private static void assertNoPostPhaseFields(Map<String, Object> body) {
        assertThat(body).doesNotContainKeys(
                "attachments", "transfers", "ai_runs", "ai_reviews", "notifications", "audit_logs",
                "active_dedup_key", "dedup_key", "due_response_at", "due_resolve_at",
                "response_sla_result", "resolve_sla_result", "password_hash", "owner_token");
    }

    private static void assertFields(Map<String, Object> actual, Object... keyValues) {
        for (int index = 0; index < keyValues.length; index += 2) {
            String key = (String) keyValues[index];
            Object expected = keyValues[index + 1];
            Object value = actual.get(key);
            if (expected == null) {
                assertThat(value).as(key).isNull();
            } else if (expected instanceof Number expectedNumber && value instanceof Number valueNumber
                    && isIntegral(expectedNumber) && isIntegral(valueNumber)) {
                assertThat(valueNumber.longValue()).as(key).isEqualTo(expectedNumber.longValue());
            } else {
                assertThat(actual).containsEntry(key, expected);
            }
        }
    }

    private static boolean isIntegral(Number number) {
        return number instanceof Byte || number instanceof Short
                || number instanceof Integer || number instanceof Long;
    }
}
