package com.equipops.workorder.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.intake.IntakeRepository.NewEquipmentEvent;
import com.equipops.intake.IntakeRepository.NewSourceEvent;
import com.equipops.permit.PermitRepository.NewPermitCheck;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryInventoryRepository;
import com.equipops.testsupport.InMemoryPermitRepository;
import com.equipops.testsupport.InMemoryRepairRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.QueryIntegrationTestConfig;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-query-jwt-secret-at-least-32-bytes-long"
        })
@Import(QueryIntegrationTestConfig.class)
class WorkOrderQueryHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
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

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Autowired
    private MutableClock clock;

    @Autowired
    private InMemoryCatalogRepository catalogRepository;

    @Autowired
    private InMemoryUserRepository userRepository;

    @Autowired
    private InMemoryWorkOrderRepository workOrderRepository;

    @Autowired
    private InMemoryIntakeRepository intakeRepository;

    @Autowired
    private InMemoryPermitRepository permitRepository;

    @Autowired
    private InMemoryRepairRepository repairRepository;

    @Autowired
    private InMemoryInventoryRepository inventoryRepository;

    @Autowired
    private RecordingAuditRecorder auditRecorder;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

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
    void resetData() {
        clock.setInstant(T0);
        catalogRepository.clear();
        userRepository.clear();
        workOrderRepository.clear();
        intakeRepository.clear();
        permitRepository.clear();
        repairRepository.clear();
        inventoryRepository.clear();
        auditRecorder.clear();

        operator1Id = userRepository.addUser(
                "operator1", "一车间操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        operator2Id = userRepository.addUser(
                "operator2", "二车间操作工", "DemoPass123", Role.OPERATOR, "workshop_2", true);
        technician1Id = userRepository.addUser(
                "technician1", "维修工甲", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        technician2Id = userRepository.addUser(
                "technician2", "维修工乙", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        supervisorId = userRepository.addUser(
                "supervisor1", "维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        storekeeperId = userRepository.addUser(
                "storekeeper1", "备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        operator1Token = token(operator1Id, "operator1", Role.OPERATOR, "workshop_1");
        operator2Token = token(operator2Id, "operator2", Role.OPERATOR, "workshop_2");
        technician1Token = token(technician1Id, "technician1", Role.TECHNICIAN, "workshop_1");
        technician2Token = token(technician2Id, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_W1_A, "CP-01-001", "1号空压机", "workshop_1", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_W2_B, "CP-02-001", "二车间1号空压机", "workshop_2", "B"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_W1_C, "CP-01-003", "3号空压机", "workshop_1", "C"));
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "overheat", "排气温度高", "urgent", "air_compressor", List.of("E057", "高温")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "noise", "异常噪声", "medium", "air_compressor", List.of("E034", "异响")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "oil_leak", "润滑油泄漏", "high", "air_compressor", List.of("E045", "漏油")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "low_pressure", "排气压力低", "high", "air_compressor", List.of("E021", "低压")), true);

        seedOrders();
        seedDetailBlocks();
        seedReservationsAndMovements();
    }

    @Test
    void listAppliesDefaultSortingPaginationAndRoleScopesWithSchemaValidation() throws Exception {
        HttpResponse<String> supervisorAll = get("/api/work-orders", supervisorToken);
        assertThat(supervisorAll.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", supervisorAll.body());
        Map<String, Object> supervisorBody = json(supervisorAll);
        assertThat(supervisorBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(supervisorBody.get("page")).isEqualTo(1);
        assertThat(supervisorBody.get("size")).isEqualTo(20);
        assertThat(((Number) supervisorBody.get("total")).longValue()).isEqualTo(6L);
        assertThat(ids(supervisorBody)).containsExactly(
                ORDER_CANCELLED, ORDER_EMPTY, ORDER_TECH_REPORTED,
                ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE, ORDER_RICH);
        for (Map<String, Object> item : items(supervisorBody)) {
            assertThat(item.keySet()).isEqualTo(BASIC_FULL_FIELDS);
        }

        HttpResponse<String> pageTwo = get("/api/work-orders?page=2&size=2", supervisorToken);
        assertThat(pageTwo.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", pageTwo.body());
        Map<String, Object> pageTwoBody = json(pageTwo);
        assertThat(pageTwoBody.get("page")).isEqualTo(2);
        assertThat(pageTwoBody.get("size")).isEqualTo(2);
        assertThat(((Number) pageTwoBody.get("total")).longValue()).isEqualTo(6L);
        assertThat(ids(pageTwoBody)).containsExactly(ORDER_TECH_REPORTED, ORDER_W2_REPORTED_BY_OP1);

        HttpResponse<String> beyond = get("/api/work-orders?page=99&size=2", supervisorToken);
        assertThat(beyond.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", beyond.body());
        assertThat(ids(json(beyond))).isEmpty();
        assertThat(((Number) json(beyond).get("total")).longValue()).isEqualTo(6L);
        assertThat(json(beyond).get("page")).isEqualTo(99);

        HttpResponse<String> operator1 = get("/api/work-orders", operator1Token);
        assertThat(operator1.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", operator1.body());
        assertThat(ids(json(operator1))).containsExactly(
                ORDER_CANCELLED, ORDER_EMPTY, ORDER_TECH_REPORTED,
                ORDER_W2_REPORTED_BY_OP1, ORDER_RICH);

        HttpResponse<String> operator2 = get("/api/work-orders", operator2Token);
        assertThat(operator2.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", operator2.body());
        assertThat(ids(json(operator2))).containsExactly(ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE);

        HttpResponse<String> technician1 = get("/api/work-orders", technician1Token);
        assertThat(technician1.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", technician1.body());
        assertThat(ids(json(technician1))).containsExactly(ORDER_TECH_REPORTED, ORDER_RICH);

        HttpResponse<String> technician2 = get("/api/work-orders", technician2Token);
        assertThat(technician2.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", technician2.body());
        assertThat(ids(json(technician2))).containsExactly(
                ORDER_TECH_REPORTED, ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE);

        HttpResponse<String> storekeeper = get("/api/work-orders", storekeeperToken);
        assertThat(storekeeper.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", storekeeper.body());
        Map<String, Object> storekeeperBody = json(storekeeper);
        assertThat(ids(storekeeperBody)).containsExactly(ORDER_W2_REPORTED_BY_OP1, ORDER_RICH);
        assertThat(((Number) storekeeperBody.get("total")).longValue()).isEqualTo(2L);
        for (Map<String, Object> item : items(storekeeperBody)) {
            assertThat(item.keySet()).isEqualTo(BASIC_STOREKEEPER_FIELDS);
        }
    }

    @Test
    void listAppliesContractFiltersAndRejectsInvalidParameters() throws Exception {
        assertThat(ids(json(get("/api/work-orders?status=assigned", supervisorToken))))
                .containsExactly(ORDER_TECH_REPORTED, ORDER_W2_NOISE);
        assertThat(ids(json(get("/api/work-orders?equipment_id=100", supervisorToken))))
                .containsExactly(ORDER_TECH_REPORTED, ORDER_RICH);
        assertThat(ids(json(get("/api/work-orders?equipment_id=300", supervisorToken))))
                .containsExactly(ORDER_CANCELLED, ORDER_EMPTY);
        assertThat(ids(json(get("/api/work-orders?assigned_to=" + technician2Id, supervisorToken))))
                .containsExactly(ORDER_TECH_REPORTED, ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE);
        assertThat(ids(json(get("/api/work-orders?assigned_to=" + technician1Id, supervisorToken))))
                .containsExactly(ORDER_RICH);
        assertThat(ids(json(get("/api/work-orders?fault_type_code=noise", supervisorToken))))
                .containsExactly(ORDER_W2_NOISE);
        assertThat(ids(json(get("/api/work-orders?fault_type_code=oil_leak", supervisorToken))))
                .containsExactly(ORDER_CANCELLED, ORDER_TECH_REPORTED);
        assertThat(ids(json(get("/api/work-orders?sla_class=A", supervisorToken))))
                .containsExactly(ORDER_RICH);
        assertThat(ids(json(get("/api/work-orders?sla_class=B", supervisorToken))))
                .containsExactly(ORDER_TECH_REPORTED, ORDER_W2_REPORTED_BY_OP1, ORDER_W2_NOISE);
        assertThat(ids(json(get("/api/work-orders?sla_class=C", supervisorToken))))
                .containsExactly(ORDER_CANCELLED, ORDER_EMPTY);
        assertThat(ids(json(get(
                "/api/work-orders?status=assigned&assigned_to=" + technician2Id, supervisorToken))))
                .containsExactly(ORDER_TECH_REPORTED, ORDER_W2_NOISE);
        assertThat(ids(json(get(
                "/api/work-orders?equipment_id=100&status=assigned", supervisorToken))))
                .containsExactly(ORDER_TECH_REPORTED);

        HttpResponse<String> noMatch = get("/api/work-orders?fault_type_code=unknown_code", supervisorToken);
        assertThat(noMatch.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", noMatch.body());
        assertThat(ids(json(noMatch))).isEmpty();
        assertThat(((Number) json(noMatch).get("total")).longValue()).isZero();

        HttpResponse<String> maxSize = get("/api/work-orders?page=1&size=100", supervisorToken);
        assertThat(maxSize.statusCode()).isEqualTo(200);
        assertThat(json(maxSize).get("size")).isEqualTo(100);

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
            HttpResponse<String> response = get("/api/work-orders?" + query, supervisorToken);
            assertError(response, 400, "VALIDATION_ERROR");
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
        assertThat(response.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", response.body());
        Map<String, Object> body = json(response);
        assertThat(body.keySet()).isEqualTo(with(
                BASIC_FULL_FIELDS, "source_events", "safety_permits", "repair_cycles",
                "acceptance_records", "reservations"));
        assertNoPostPhaseFields(body);
        assertThat(((Number) body.get("id")).longValue()).isEqualTo(ORDER_RICH);
        assertThat(body.get("order_no")).isEqualTo("WO-20261217-0101");
        assertThat(((Number) body.get("equipment_id")).longValue()).isEqualTo(EQUIPMENT_W1_A);
        assertThat(body.get("equipment_asset_code")).isEqualTo("CP-01-001");
        assertThat(body.get("equipment_name")).isEqualTo("1号空压机");
        assertThat(body.get("workshop")).isEqualTo("workshop_1");
        assertThat(body.get("equipment_type")).isEqualTo("air_compressor");
        assertThat(body.get("status")).isEqualTo("completed");
        assertThat(body.get("fault_type_code")).isEqualTo("overheat");
        assertThat(body.get("fault_type_name")).isEqualTo("排气温度高");
        assertThat(body.get("priority")).isEqualTo("urgent");
        assertThat(body.get("title")).isEqualTo("CP-01-001 排气温度高");
        assertThat(body.get("description")).isEqualTo("设备高温");
        assertThat(body.get("is_downtime")).isEqualTo(true);
        assertThat(((Number) body.get("reporter_id")).longValue()).isEqualTo(operator1Id);
        assertThat(((Number) body.get("assigned_to")).longValue()).isEqualTo(technician1Id);
        assertThat(((Number) body.get("assigned_by")).longValue()).isEqualTo(supervisorId);
        assertThat(body.get("assigned_at")).isEqualTo(T1.toString());
        assertThat(body.get("accepted_at")).isEqualTo(T2.toString());
        assertThat(body.get("start_repair_at")).isEqualTo(T3.toString());
        assertThat(body.get("submit_acceptance_at")).isEqualTo(T4.toString());
        assertThat(body.get("first_submitted_at")).isEqualTo(T4.toString());
        assertThat(body.get("accepted_acceptance_at")).isEqualTo(T5.toString());
        assertThat(body.get("closed_at")).isEqualTo(T6.toString());
        assertThat(((Number) body.get("closed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(body).containsKey("cancel_reason");
        assertThat(body.get("cancel_reason")).isNull();
        assertThat(body.get("sla_class")).isEqualTo("A");
        assertThat(body.get("created_at")).isEqualTo(T0.toString());
        assertThat(body.get("updated_at")).isEqualTo(T6.toString());

        List<Map<String, Object>> sourceEvents = list(body.get("source_events"));
        assertThat(sourceEvents).hasSize(2);
        for (Map<String, Object> event : sourceEvents) {
            assertThat(event.keySet()).isEqualTo(SOURCE_EVENT_FULL_FIELDS);
        }
        Map<String, Object> manualEvent = sourceEvents.get(0);
        assertThat(manualEvent.get("work_order_id")).isEqualTo((int) ORDER_RICH);
        assertThat(manualEvent.get("source_type")).isEqualTo("manual_report");
        assertThat(manualEvent.get("source_event_id")).isEqualTo("11111111-1111-4111-8111-111111111111");
        assertThat(manualEvent.get("event_type")).isEqualTo("report");
        assertThat(manualEvent.get("event_time")).isEqualTo(T0.toString());
        assertThat(manualEvent.get("source_fault_code")).isNull();
        assertThat(manualEvent.get("raw_fault_text")).isEqualTo("设备高温");
        assertThat(manualEvent.get("dedup_review_status")).isEqualTo("none");
        assertThat(manualEvent.get("dedup_review_reason")).isNull();
        assertThat(manualEvent.get("reviewed_by")).isNull();
        assertThat(manualEvent.get("reviewed_at")).isNull();
        assertThat(manualEvent.get("review_comment")).isNull();
        Map<String, Object> alarmEvent = sourceEvents.get(1);
        assertThat(alarmEvent.get("source_type")).isEqualTo("alarm");
        assertThat(alarmEvent.get("event_type")).isEqualTo("alarm");
        assertThat(alarmEvent.get("event_time")).isEqualTo(T0.plusSeconds(300).toString());
        assertThat(alarmEvent.get("source_fault_code")).isEqualTo("E057");
        assertThat(alarmEvent.get("raw_fault_text")).isEqualTo("高温报警");
        assertThat(alarmEvent.get("dedup_review_status")).isEqualTo("resolved_merged");
        assertThat(alarmEvent.get("dedup_review_reason")).isEqualTo("over_300s");
        assertThat(((Number) alarmEvent.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(alarmEvent.get("reviewed_at")).isEqualTo(T0.plusSeconds(600).toString());
        assertThat(alarmEvent.get("review_comment")).isEqualTo("确认并入");

        List<Map<String, Object>> permits = list(body.get("safety_permits"));
        assertThat(permits).hasSize(2);
        for (Map<String, Object> permit : permits) {
            assertThat(permit.keySet()).isEqualTo(PERMIT_VERSION_FIELDS);
        }
        assertThat(permits.get(0).get("version")).isEqualTo(1);
        assertThat(permits.get(0).get("result")).isEqualTo("HOLD");
        assertThat(permits.get(1).get("version")).isEqualTo(2);
        assertThat(permits.get(1).get("result")).isEqualTo("RELEASE");
        List<Map<String, Object>> checks = list(permits.get(1).get("checks"));
        assertThat(checks).hasSize(2);
        for (Map<String, Object> check : checks) {
            assertThat(check.keySet()).isEqualTo(PERMIT_CHECK_FULL_FIELDS);
        }
        Map<String, Object> approvalCheck = checks.stream()
                .filter(check -> "shutdown_window".equals(check.get("check_code")))
                .findFirst().orElseThrow();
        assertThat(approvalCheck.get("check_type")).isEqualTo("approval");
        assertThat(approvalCheck.get("status")).isEqualTo("approved");
        assertThat(approvalCheck.get("review_comment")).isEqualTo("批准停机窗口");
        assertThat(((Number) approvalCheck.get("reviewed_by")).longValue()).isEqualTo(supervisorId);

        List<Map<String, Object>> cycles = list(body.get("repair_cycles"));
        assertThat(cycles).hasSize(2);
        for (Map<String, Object> cycle : cycles) {
            assertThat(cycle.keySet()).isEqualTo(REPAIR_CYCLE_FIELDS);
        }
        Map<String, Object> firstCycle = cycles.get(0);
        assertThat(firstCycle.get("cycle_no")).isEqualTo(1);
        assertThat(firstCycle.get("started_at")).isEqualTo(T3.toString());
        assertThat(firstCycle.get("ended_at")).isEqualTo(T4.toString());
        assertThat(((Number) firstCycle.get("pause_seconds")).longValue()).isEqualTo(120L);
        assertThat(firstCycle.get("is_rework")).isEqualTo(false);
        Map<String, Object> repairRecord = map(firstCycle.get("repair_record"));
        assertThat(repairRecord.keySet()).isEqualTo(REPAIR_RECORD_FIELDS);
        assertThat(repairRecord.get("cause")).isEqualTo("轴承过热");
        assertThat(repairRecord.get("measures")).isEqualTo("更换润滑脂");
        assertThat(repairRecord.get("test_result")).isEqualTo("温度恢复正常");
        assertThat(repairRecord.get("labor_hours")).isEqualTo("2.50");
        assertThat(((Number) repairRecord.get("submitted_by")).longValue()).isEqualTo(technician1Id);
        Map<String, Object> secondCycle = cycles.get(1);
        assertThat(secondCycle.get("cycle_no")).isEqualTo(2);
        assertThat(secondCycle.get("is_rework")).isEqualTo(true);
        assertThat(secondCycle).containsKey("repair_record");
        assertThat(secondCycle.get("repair_record")).isNull();

        List<Map<String, Object>> acceptances = list(body.get("acceptance_records"));
        assertThat(acceptances).hasSize(2);
        for (Map<String, Object> acceptance : acceptances) {
            assertThat(acceptance.keySet()).isEqualTo(ACCEPTANCE_RECORD_FIELDS);
        }
        assertThat(acceptances.get(0).get("result")).isEqualTo("rejected");
        assertThat(acceptances.get(0).get("comment")).isEqualTo("仍有异响");
        assertThat(acceptances.get(0).get("rework_reason")).isEqualTo("复检仍有异响");
        assertThat(((Number) acceptances.get(0).get("accepted_by")).longValue()).isEqualTo(operator1Id);
        assertThat(acceptances.get(0).get("accepted_at")).isEqualTo(T4.toString());
        assertThat(acceptances.get(1).get("result")).isEqualTo("passed");
        assertThat(acceptances.get(1).get("comment")).isEqualTo("合格");
        assertThat(acceptances.get(1).get("rework_reason")).isNull();

        List<Map<String, Object>> reservations = list(body.get("reservations"));
        assertThat(reservations).hasSize(2);
        for (Map<String, Object> reservation : reservations) {
            assertThat(reservation.keySet()).isEqualTo(RESERVATION_FULL_FIELDS);
        }
        Map<String, Object> priceReservation = reservations.get(0);
        assertThat(priceReservation.get("part_code")).isEqualTo("SP-SEAL-001");
        assertThat(priceReservation.get("name")).isEqualTo("密封圈");
        assertThat(priceReservation.get("unit")).isEqualTo("件");
        assertThat(priceReservation.get("quantity")).isEqualTo("5.00");
        assertThat(priceReservation.get("issued_quantity")).isEqualTo("2.00");
        assertThat(priceReservation.get("released_quantity")).isEqualTo("1.00");
        assertThat(priceReservation.get("returned_quantity")).isEqualTo("1.00");
        assertThat(priceReservation.get("status")).isEqualTo("partially_issued");
        assertThat(priceReservation.get("unit_price")).isEqualTo("12.50");
        assertThat(priceReservation.get("currency")).isEqualTo("CNY");
        assertThat(((Number) priceReservation.get("created_by")).longValue()).isEqualTo(technician1Id);
        Map<String, Object> nullPriceReservation = reservations.get(1);
        assertThat(nullPriceReservation.get("part_code")).isEqualTo("SP-PIPE-002");
        assertThat(nullPriceReservation.get("quantity")).isEqualTo("1.00");
        assertThat(nullPriceReservation.get("unit_price")).isNull();
        assertThat(nullPriceReservation.get("currency")).isNull();
    }

    @Test
    void operatorDetailTrimsBlocksToFrozenSummaryProjection() throws Exception {
        HttpResponse<String> response = get("/api/work-orders/" + ORDER_RICH, operator1Token);
        assertThat(response.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", response.body());
        Map<String, Object> body = json(response);
        assertThat(body.keySet()).isEqualTo(with(
                BASIC_FULL_FIELDS, "source_events", "safety_permits",
                "acceptance_records", "reservations"));
        assertThat(body).doesNotContainKey("repair_cycles");
        assertNoPostPhaseFields(body);

        List<Map<String, Object>> sourceEvents = list(body.get("source_events"));
        assertThat(sourceEvents).hasSize(2);
        for (Map<String, Object> event : sourceEvents) {
            assertThat(event.keySet()).isEqualTo(SOURCE_EVENT_BRIEF_FIELDS);
        }
        assertThat(sourceEvents.get(0).get("source_type")).isEqualTo("manual_report");
        assertThat(sourceEvents.get(0).get("event_time")).isEqualTo(T0.toString());
        assertThat(sourceEvents.get(1).get("source_type")).isEqualTo("alarm");
        assertThat(sourceEvents.get(1).get("event_time")).isEqualTo(T0.plusSeconds(300).toString());

        List<Map<String, Object>> permits = list(body.get("safety_permits"));
        assertThat(permits).hasSize(1);
        assertThat(permits.get(0).keySet()).isEqualTo(PERMIT_SUMMARY_FIELDS);
        assertThat(permits.get(0).get("version")).isEqualTo(2);
        assertThat(permits.get(0).get("result")).isEqualTo("RELEASE");
        assertThat(permits.get(0).get("evaluated_at")).isEqualTo(T3.toString());
        assertThat(response.body()).doesNotContain("evidence", "review_comment", "check_code", "checks");

        List<Map<String, Object>> acceptances = list(body.get("acceptance_records"));
        assertThat(acceptances).hasSize(2);
        for (Map<String, Object> acceptance : acceptances) {
            assertThat(acceptance.keySet()).isEqualTo(ACCEPTANCE_RECORD_FIELDS);
        }

        List<Map<String, Object>> reservations = list(body.get("reservations"));
        assertThat(reservations).hasSize(2);
        for (Map<String, Object> reservation : reservations) {
            assertThat(reservation.keySet()).isEqualTo(RESERVATION_SUMMARY_FIELDS);
        }
        assertThat(reservations.get(0).get("part_code")).isEqualTo("SP-SEAL-001");
        assertThat(reservations.get(0).get("quantity")).isEqualTo("5.00");
        assertThat(reservations.get(0).get("status")).isEqualTo("partially_issued");
        assertThat(response.body()).doesNotContain("unit_price", "currency", "12.50", "created_by");
    }

    @Test
    void technicianDetailTrimsPermitReviewCommentsAndPrices() throws Exception {
        HttpResponse<String> response = get("/api/work-orders/" + ORDER_RICH, technician1Token);
        assertThat(response.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", response.body());
        Map<String, Object> body = json(response);
        assertThat(body.keySet()).isEqualTo(with(
                BASIC_FULL_FIELDS, "source_events", "safety_permits", "repair_cycles",
                "acceptance_records", "reservations"));
        assertNoPostPhaseFields(body);

        List<Map<String, Object>> permits = list(body.get("safety_permits"));
        assertThat(permits).hasSize(2);
        for (Map<String, Object> permit : permits) {
            assertThat(permit.keySet()).isEqualTo(PERMIT_VERSION_FIELDS);
            for (Map<String, Object> check : list(permit.get("checks"))) {
                assertThat(check.keySet()).isEqualTo(PERMIT_CHECK_TECHNICIAN_FIELDS);
                assertThat(check).doesNotContainKey("review_comment");
            }
        }
        Map<String, Object> approvalCheck = list(permits.get(1).get("checks")).stream()
                .filter(check -> "shutdown_window".equals(check.get("check_code")))
                .findFirst().orElseThrow();
        assertThat(approvalCheck.get("status")).isEqualTo("approved");
        assertThat(((Number) approvalCheck.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(response.body()).doesNotContain("同意", "批准停机窗口");
        assertThat(jsonMapper.writeValueAsString(permits)).doesNotContain("review_comment");

        List<Map<String, Object>> cycles = list(body.get("repair_cycles"));
        assertThat(cycles).hasSize(2);
        assertThat(cycles.get(0).get("repair_record")).isNotNull();
        assertThat(cycles.get(1).get("repair_record")).isNull();
        assertThat(list(body.get("acceptance_records"))).hasSize(2);

        List<Map<String, Object>> reservations = list(body.get("reservations"));
        assertThat(reservations).hasSize(2);
        for (Map<String, Object> reservation : reservations) {
            assertThat(reservation.keySet()).isEqualTo(RESERVATION_TECHNICIAN_FIELDS);
            assertThat(reservation).doesNotContainKeys("unit_price", "currency");
        }
        assertThat(response.body()).doesNotContain("unit_price", "currency", "12.50");

        HttpResponse<String> ownReported = get("/api/work-orders/" + ORDER_TECH_REPORTED, technician1Token);
        assertThat(ownReported.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", ownReported.body());
        Map<String, Object> ownReportedBody = json(ownReported);
        assertThat(((Number) ownReportedBody.get("reporter_id")).longValue()).isEqualTo(technician1Id);
        assertThat(((Number) ownReportedBody.get("assigned_to")).longValue()).isEqualTo(technician2Id);
        assertThat(ownReportedBody.get("description")).isEqualTo("发现漏油");
    }

    @Test
    void storekeeperDetailReturnsBasicSubsetAndFullReservationsOnly() throws Exception {
        HttpResponse<String> response = get("/api/work-orders/" + ORDER_RICH, storekeeperToken);
        assertThat(response.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", response.body());
        Map<String, Object> body = json(response);
        assertThat(body.keySet()).isEqualTo(with(BASIC_STOREKEEPER_FIELDS, "reservations"));
        assertNoPostPhaseFields(body);
        assertThat(body).doesNotContainKeys("description", "title", "reporter_id", "priority",
                "source_events", "safety_permits", "repair_cycles", "acceptance_records");
        List<Map<String, Object>> reservations = list(body.get("reservations"));
        assertThat(reservations).hasSize(2);
        for (Map<String, Object> reservation : reservations) {
            assertThat(reservation.keySet()).isEqualTo(RESERVATION_FULL_FIELDS);
        }
        assertThat(reservations.get(0).get("unit_price")).isEqualTo("12.50");
        assertThat(reservations.get(0).get("currency")).isEqualTo("CNY");
        assertThat(reservations.get(1).get("unit_price")).isNull();

        HttpResponse<String> movementLinked = get(
                "/api/work-orders/" + ORDER_W2_REPORTED_BY_OP1, storekeeperToken);
        assertThat(movementLinked.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", movementLinked.body());
        Map<String, Object> movementLinkedBody = json(movementLinked);
        assertThat(movementLinkedBody.keySet())
                .isEqualTo(with(BASIC_STOREKEEPER_FIELDS, "reservations"));
        assertThat(list(movementLinkedBody.get("reservations"))).isEmpty();
        assertThat(movementLinkedBody).doesNotContainKeys(
                "source_events", "safety_permits", "repair_cycles", "acceptance_records");
    }

    @Test
    void detailHandlesEmptyBlocksNullFieldsAndCancellationReason() throws Exception {
        HttpResponse<String> supervisorEmpty = get("/api/work-orders/" + ORDER_W2_NOISE, supervisorToken);
        assertThat(supervisorEmpty.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", supervisorEmpty.body());
        Map<String, Object> body = json(supervisorEmpty);
        assertThat(body.get("description")).isNull();
        assertThat(body.get("accepted_at")).isNull();
        assertThat(body.get("start_repair_at")).isNull();
        assertThat(body.get("submit_acceptance_at")).isNull();
        assertThat(body.get("first_submitted_at")).isNull();
        assertThat(body.get("accepted_acceptance_at")).isNull();
        assertThat(body.get("closed_at")).isNull();
        assertThat(body.get("closed_by")).isNull();
        assertThat(body.get("cancel_reason")).isNull();
        assertThat(((Number) body.get("assigned_to")).longValue()).isEqualTo(technician2Id);
        assertThat(list(body.get("source_events"))).isEmpty();
        assertThat(list(body.get("safety_permits"))).isEmpty();
        assertThat(list(body.get("repair_cycles"))).isEmpty();
        assertThat(list(body.get("acceptance_records"))).isEmpty();
        assertThat(list(body.get("reservations"))).isEmpty();

        HttpResponse<String> operatorEmpty = get("/api/work-orders/" + ORDER_EMPTY, operator1Token);
        assertThat(operatorEmpty.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", operatorEmpty.body());
        Map<String, Object> operatorBody = json(operatorEmpty);
        assertThat(operatorBody.get("status")).isEqualTo("pending_dispatch");
        assertThat(operatorBody.get("assigned_to")).isNull();
        assertThat(operatorBody.get("assigned_by")).isNull();
        assertThat(operatorBody.get("assigned_at")).isNull();
        assertThat(operatorBody.get("reporter_id")).isEqualTo((int) operator1Id);
        assertThat(list(operatorBody.get("source_events"))).isEmpty();
        assertThat(list(operatorBody.get("safety_permits"))).isEmpty();
        assertThat(list(operatorBody.get("acceptance_records"))).isEmpty();
        assertThat(list(operatorBody.get("reservations"))).isEmpty();
        assertThat(operatorBody).doesNotContainKey("repair_cycles");

        HttpResponse<String> cancelled = get("/api/work-orders/" + ORDER_CANCELLED, operator1Token);
        assertThat(cancelled.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", cancelled.body());
        Map<String, Object> cancelledBody = json(cancelled);
        assertThat(cancelledBody.get("status")).isEqualTo("cancelled");
        assertThat(cancelledBody.get("cancel_reason")).isEqualTo("报修信息有误");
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
        assertThat(operatorPermits.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("SafetyPermitSummaryResponse", operatorPermits.body());
        Map<String, Object> operatorPermitsBody = json(operatorPermits);
        assertThat(operatorPermitsBody.keySet()).containsExactlyInAnyOrder("latest_version", "current");
        assertThat(operatorPermitsBody.get("latest_version")).isEqualTo(2);
        assertThat(map(operatorPermitsBody.get("current")).keySet()).isEqualTo(PERMIT_SUMMARY_FIELDS);
        assertThat(operatorPermits.body()).doesNotContain("evidence", "checks", "review_comment");

        HttpResponse<String> technicianPermits = get(permitsPath, technician1Token);
        assertThat(technicianPermits.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("SafetyPermitHistoryTechnicianResponse", technicianPermits.body());
        Map<String, Object> technicianPermitsBody = json(technicianPermits);
        assertThat(technicianPermitsBody.keySet()).containsExactlyInAnyOrder("latest_version", "permits");
        List<Map<String, Object>> technicianPermitVersions = list(technicianPermitsBody.get("permits"));
        assertThat(technicianPermitVersions).hasSize(2);
        for (Map<String, Object> permit : technicianPermitVersions) {
            assertThat(permit.keySet()).isEqualTo(PERMIT_VERSION_FIELDS);
            for (Map<String, Object> check : list(permit.get("checks"))) {
                assertThat(check.keySet()).isEqualTo(PERMIT_CHECK_TECHNICIAN_FIELDS);
            }
        }
        assertThat(technicianPermits.body()).doesNotContain("review_comment", "批准停机窗口");

        HttpResponse<String> supervisorPermits = get(permitsPath, supervisorToken);
        assertThat(supervisorPermits.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("SafetyPermitHistoryFullResponse", supervisorPermits.body());
        Map<String, Object> supervisorPermitsBody = json(supervisorPermits);
        assertThat(list(supervisorPermitsBody.get("permits"))).hasSize(2);
        assertThat(supervisorPermits.body()).contains("review_comment", "批准停机窗口");

        HttpResponse<String> emptyOperatorPermits = get(
                "/api/work-orders/" + ORDER_W2_NOISE + "/safety-permits", operator2Token);
        assertThat(emptyOperatorPermits.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("SafetyPermitSummaryResponse", emptyOperatorPermits.body());
        assertThat(json(emptyOperatorPermits).get("latest_version")).isEqualTo(0);
        assertThat(json(emptyOperatorPermits).get("current")).isNull();
        HttpResponse<String> emptySupervisorPermits = get(
                "/api/work-orders/" + ORDER_W2_NOISE + "/safety-permits", supervisorToken);
        assertThat(emptySupervisorPermits.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("SafetyPermitHistoryFullResponse", emptySupervisorPermits.body());
        assertThat(list(json(emptySupervisorPermits).get("permits"))).isEmpty();

        String reservationsPath = "/api/work-orders/" + ORDER_RICH + "/reservations";
        assertError(get(reservationsPath, null), 401, "AUTH_INVALID_CREDENTIALS");
        assertError(get(reservationsPath, operator2Token), 404, "NOT_FOUND");
        assertError(get(reservationsPath, technician2Token), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/99999/reservations", supervisorToken), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/0/reservations", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders/abc/reservations", supervisorToken), 400, "VALIDATION_ERROR");

        HttpResponse<String> operatorReservations = get(reservationsPath, operator1Token);
        assertThat(operatorReservations.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("ReservationListResponse", operatorReservations.body());
        Map<String, Object> operatorReservationsBody = json(operatorReservations);
        assertThat(operatorReservationsBody.keySet()).containsExactly("reservations");
        List<Map<String, Object>> operatorReservationItems = list(
                operatorReservationsBody.get("reservations"));
        assertThat(operatorReservationItems).hasSize(2);
        for (Map<String, Object> reservation : operatorReservationItems) {
            assertThat(reservation.keySet()).isEqualTo(RESERVATION_SUMMARY_FIELDS);
        }
        assertThat(operatorReservations.body()).doesNotContain(
                "movements", "unit_price", "currency", "12.50");

        HttpResponse<String> technicianReservations = get(reservationsPath, technician1Token);
        assertThat(technicianReservations.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("ReservationListResponse", technicianReservations.body());
        Map<String, Object> technicianReservationsBody = json(technicianReservations);
        assertThat(technicianReservationsBody.keySet())
                .containsExactlyInAnyOrder("reservations", "movements");
        for (Map<String, Object> reservation : list(technicianReservationsBody.get("reservations"))) {
            assertThat(reservation.keySet()).isEqualTo(RESERVATION_TECHNICIAN_FIELDS);
        }
        List<Map<String, Object>> techMovements = list(technicianReservationsBody.get("movements"));
        assertThat(techMovements).hasSize(1);
        assertThat(techMovements.get(0).keySet()).isEqualTo(STOCK_MOVEMENT_FIELDS);
        assertThat(techMovements.get(0).get("type")).isEqualTo("issue");
        assertThat(techMovements.get(0).get("quantity")).isEqualTo("2.00");
        assertThat(technicianReservations.body()).doesNotContain("unit_price", "currency", "12.50");

        for (HttpResponse<String> fullResponse : List.of(
                get(reservationsPath, supervisorToken),
                get(reservationsPath, storekeeperToken))) {
            assertThat(fullResponse.statusCode()).isEqualTo(200);
            OpenApiSchemaValidator.validate("ReservationListResponse", fullResponse.body());
            Map<String, Object> fullBody = json(fullResponse);
            assertThat(fullBody.keySet()).containsExactlyInAnyOrder("reservations", "movements");
            Map<String, Object> firstReservation = list(fullBody.get("reservations")).get(0);
            assertThat(firstReservation.keySet()).isEqualTo(RESERVATION_FULL_FIELDS);
            assertThat(firstReservation.get("unit_price")).isEqualTo("12.50");
            assertThat(firstReservation.get("currency")).isEqualTo("CNY");
            assertThat(list(fullBody.get("movements"))).hasSize(1);
        }

        assertError(get("/api/work-orders/" + ORDER_EMPTY + "/reservations", storekeeperToken),
                404, "NOT_FOUND");
        HttpResponse<String> movementOnly = get(
                "/api/work-orders/" + ORDER_W2_REPORTED_BY_OP1 + "/reservations", storekeeperToken);
        assertThat(movementOnly.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("ReservationListResponse", movementOnly.body());
        Map<String, Object> movementOnlyBody = json(movementOnly);
        assertThat(list(movementOnlyBody.get("reservations"))).isEmpty();
        assertThat(list(movementOnlyBody.get("movements"))).hasSize(1);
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

    private EquipmentRecord equipment(long id, String assetCode, String name, String workshop, String criticality) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", workshop, "站房", criticality,
                "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path)).GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertError(HttpResponse<String> response, int expectedStatus, String expectedCode) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expectedStatus);
        OpenApiSchemaValidator.validate("ErrorResponse", response.body());
        assertThat(json(response).get("code")).isEqualTo(expectedCode);
    }

    private List<Long> ids(Map<String, Object> pageBody) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> item : items(pageBody)) {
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

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> items(Map<String, Object> pageBody) {
        return (List<Map<String, Object>>) pageBody.get("items");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> list(Object value) {
        return (List<Map<String, Object>>) value;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }
}
