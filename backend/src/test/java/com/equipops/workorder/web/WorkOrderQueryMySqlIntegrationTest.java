package com.equipops.workorder.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OpenApiSchemaValidator;

import tools.jackson.databind.json.JsonMapper;

/**
 * Real MySQL 8.4 verification of work-order list/detail projections and
 * audit-log queries: joins, JSON payload extraction, filtering, stable
 * descending pagination, role scope and desensitization. Skipped when Docker
 * is unavailable.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-query-jwt-secret-at-least-32-bytes-long"
        })
@Import(WorkOrderQueryMySqlIntegrationTest.TestClockConfig.class)
class WorkOrderQueryMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-17T01:05:00Z");
    private static final String PASSWORD = "DemoPass123";
    private static final Set<String> BASIC_STOREKEEPER_FIELDS = Set.of(
            "id", "order_no", "equipment_id", "equipment_asset_code", "status", "fault_type_code",
            "assigned_to", "created_at", "updated_at");
    private static final Set<String> RESERVATION_SUMMARY_FIELDS = Set.of(
            "id", "part_code", "name", "unit", "quantity", "issued_quantity", "returned_quantity",
            "released_quantity", "status");
    private static final Set<String> PERMIT_CHECK_TECHNICIAN_FIELDS = Set.of(
            "id", "permit_id", "check_code", "check_type", "required", "status", "evidence",
            "submitted_by", "submitted_at", "reviewed_by", "reviewed_at", "created_at", "updated_at");

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("equipops")
            .withUsername("equipops")
            .withPassword("equipops_test");

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final AtomicInteger keySequence = new AtomicInteger();

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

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
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        keySequence.set(0);
        cleanupBusinessRows();
        DatabaseSeeder.seed(dataSource, PASSWORD);
        jdbcTemplate.update("delete from audit_log");
        insertUser("operator2", "二车间操作工", "operator", "workshop_2");
        insertUser("technician2", "另一维修工", "technician", "workshop_1");
        operator1Id = userId("operator1");
        operator2Id = userId("operator2");
        technician1Id = userId("technician1");
        technician2Id = userId("technician2");
        supervisorId = userId("supervisor1");
        storekeeperId = userId("storekeeper1");
        operator1Token = token(operator1Id, "operator1", Role.OPERATOR, "workshop_1");
        operator2Token = token(operator2Id, "operator2", Role.OPERATOR, "workshop_2");
        technician1Token = token(technician1Id, "technician1", Role.TECHNICIAN, "workshop_1");
        technician2Token = token(technician2Id, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
    }

    @Test
    void listAndDetailQueriesRunOnRealMySqlWithRoleScopesFiltersAndSchema() throws Exception {
        long equipmentA = equipmentId("CP-01-001");
        long equipmentC = equipmentId("CP-01-003");
        long equipmentW2 = equipmentId("CP-02-001");
        long partId = sparePartId("SP-OIL-001");

        HttpResponse<String> createdA = postJson("/api/work-orders",
                reportBody(equipmentA, "overheat", "MySQL 高温A"), operator1Token, nextKey("mysql-q-a"));
        assertThat(createdA.statusCode()).isEqualTo(201);
        long orderA = ((Number) json(createdA).get("work_order_id")).longValue();
        assertThat(json(createdA).get("status")).isEqualTo("pending_dispatch");

        clock.setInstant(T1);
        HttpResponse<String> createdB = postJson("/api/work-orders",
                reportBody(equipmentW2, "noise", "MySQL 噪声B"), operator2Token, nextKey("mysql-q-b"));
        assertThat(createdB.statusCode()).isEqualTo(201);
        long orderB = ((Number) json(createdB).get("work_order_id")).longValue();

        long orderC = insertCompletedOrder(equipmentC, partId, orderB);
        long orderD = insertAssignedOrder(equipmentA);
        long orderE = insertCancelledOrder(equipmentC);

        assertThat(ids(json(get("/api/work-orders", supervisorToken))))
                .containsExactly(orderE, orderD, orderC, orderB, orderA);
        HttpResponse<String> supervisorPage = get("/api/work-orders", supervisorToken);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", supervisorPage.body());
        Map<String, Object> supervisorBody = json(supervisorPage);
        assertThat(supervisorBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(((Number) supervisorBody.get("total")).longValue()).isEqualTo(5L);
        assertThat(supervisorBody.get("page")).isEqualTo(1);
        assertThat(supervisorBody.get("size")).isEqualTo(20);

        HttpResponse<String> secondPage = get("/api/work-orders?page=2&size=2", supervisorToken);
        assertThat(secondPage.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", secondPage.body());
        assertThat(ids(json(secondPage))).containsExactly(orderC, orderB);
        assertThat(json(secondPage).get("page")).isEqualTo(2);
        assertThat(json(secondPage).get("size")).isEqualTo(2);
        assertThat(((Number) json(secondPage).get("total")).longValue()).isEqualTo(5L);
        HttpResponse<String> beyond = get("/api/work-orders?page=9&size=2", supervisorToken);
        assertThat(beyond.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", beyond.body());
        assertThat(ids(json(beyond))).isEmpty();
        assertThat(((Number) json(beyond).get("total")).longValue()).isEqualTo(5L);

        assertThat(ids(json(get("/api/work-orders", operator1Token))))
                .containsExactly(orderE, orderD, orderC, orderA);
        assertThat(ids(json(get("/api/work-orders", operator2Token))))
                .containsExactly(orderB);
        assertThat(ids(json(get("/api/work-orders", technician1Token))))
                .containsExactly(orderD, orderC);
        assertThat(ids(json(get("/api/work-orders", technician2Token)))).isEmpty();
        HttpResponse<String> storekeeperList = get("/api/work-orders", storekeeperToken);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", storekeeperList.body());
        assertThat(ids(json(storekeeperList))).containsExactly(orderC, orderB);
        for (Map<String, Object> item : items(json(storekeeperList))) {
            assertThat(item.keySet()).isEqualTo(BASIC_STOREKEEPER_FIELDS);
        }

        assertThat(ids(json(get("/api/work-orders?status=assigned", supervisorToken))))
                .containsExactly(orderD);
        assertThat(ids(json(get("/api/work-orders?equipment_id=" + equipmentA, supervisorToken))))
                .containsExactly(orderD, orderA);
        assertThat(ids(json(get("/api/work-orders?assigned_to=" + technician1Id, supervisorToken))))
                .containsExactly(orderD, orderC);
        assertThat(ids(json(get("/api/work-orders?fault_type_code=noise", supervisorToken))))
                .containsExactly(orderD, orderB);
        assertThat(ids(json(get("/api/work-orders?sla_class=A", supervisorToken))))
                .containsExactly(orderD, orderA);
        HttpResponse<String> noMatch = get("/api/work-orders?fault_type_code=none", supervisorToken);
        assertThat(noMatch.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", noMatch.body());
        assertThat(ids(json(noMatch))).isEmpty();
        assertThat(((Number) json(noMatch).get("total")).longValue()).isZero();

        assertError(get("/api/work-orders?status=bad", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders?page=0", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders?size=101", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders?page=1&page=2", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders/" + orderC, null), 401, "AUTH_INVALID_CREDENTIALS");
        assertError(get("/api/work-orders/" + orderC, operator2Token), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/" + orderC, technician2Token), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/" + orderA, storekeeperToken), 404, "NOT_FOUND");

        HttpResponse<String> supervisorDetail = get("/api/work-orders/" + orderC, supervisorToken);
        assertThat(supervisorDetail.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", supervisorDetail.body());
        Map<String, Object> supervisorDetailBody = json(supervisorDetail);
        assertThat(supervisorDetailBody.get("order_no")).isEqualTo("WO-MYSQL-9003");
        assertThat(supervisorDetailBody.get("equipment_asset_code")).isEqualTo("CP-01-003");
        assertThat(supervisorDetailBody.get("workshop")).isEqualTo("workshop_1");
        assertThat(supervisorDetailBody.get("fault_type_name")).isEqualTo("润滑油泄漏");
        assertThat(supervisorDetailBody.get("description")).isEqualTo("MySQL 漏油");
        assertThat(supervisorDetailBody.get("is_downtime")).isEqualTo(true);
        assertThat(supervisorDetailBody.get("status")).isEqualTo("completed");
        assertThat(supervisorDetailBody.get("assigned_at")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(supervisorDetailBody.get("accepted_at")).isEqualTo("2026-12-17T01:15:00Z");
        assertThat(supervisorDetailBody.get("start_repair_at")).isEqualTo("2026-12-17T01:15:00Z");
        assertThat(supervisorDetailBody.get("submit_acceptance_at")).isEqualTo("2026-12-17T01:20:00Z");
        assertThat(supervisorDetailBody.get("first_submitted_at")).isEqualTo("2026-12-17T01:20:00Z");
        assertThat(supervisorDetailBody.get("accepted_acceptance_at")).isEqualTo("2026-12-17T01:25:00Z");
        assertThat(supervisorDetailBody.get("closed_at")).isEqualTo("2026-12-17T01:30:00Z");
        assertThat(supervisorDetailBody.get("created_at")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(supervisorDetailBody.get("updated_at")).isEqualTo("2026-12-17T01:30:00Z");
        assertThat(supervisorDetailBody).doesNotContainKeys(
                "attachments", "transfers", "ai_runs", "ai_reviews", "notifications", "audit_logs",
                "active_dedup_key", "dedup_key", "due_response_at", "due_resolve_at",
                "response_sla_result", "resolve_sla_result");

        List<Map<String, Object>> sourceEvents = list(supervisorDetailBody.get("source_events"));
        assertThat(sourceEvents).hasSize(1);
        assertThat(sourceEvents.get(0).get("source_type")).isEqualTo("alarm");
        assertThat(sourceEvents.get(0).get("event_time")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(sourceEvents.get(0).get("source_fault_code")).isEqualTo("E045");
        assertThat(sourceEvents.get(0).get("raw_fault_text")).isEqualTo("MySQL 高温报警");
        assertThat(sourceEvents.get(0).get("dedup_review_status")).isEqualTo("resolved_separate");
        assertThat(sourceEvents.get(0).get("dedup_review_reason")).isEqualTo("content_conflict");
        assertThat(((Number) sourceEvents.get(0).get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(sourceEvents.get(0).get("review_comment")).isEqualTo("MySQL 裁决意见");

        List<Map<String, Object>> permits = list(supervisorDetailBody.get("safety_permits"));
        assertThat(permits).hasSize(2);
        assertThat(permits.get(0).get("version")).isEqualTo(1);
        assertThat(permits.get(0).get("result")).isEqualTo("HOLD");
        assertThat(permits.get(1).get("version")).isEqualTo(2);
        assertThat(permits.get(1).get("result")).isEqualTo("RELEASE");
        Map<String, Object> approvalCheck = list(permits.get(1).get("checks")).stream()
                .filter(check -> "shutdown_window".equals(check.get("check_code")))
                .findFirst().orElseThrow();
        assertThat(approvalCheck.get("review_comment")).isEqualTo("MySQL 批准停机");

        List<Map<String, Object>> cycles = list(supervisorDetailBody.get("repair_cycles"));
        assertThat(cycles).hasSize(2);
        assertThat(cycles.get(0).get("cycle_no")).isEqualTo(1);
        assertThat(((Number) cycles.get(0).get("pause_seconds")).longValue()).isEqualTo(60L);
        Map<String, Object> repairRecord = map(cycles.get(0).get("repair_record"));
        assertThat(repairRecord.get("cause")).isEqualTo("MySQL 漏油原因");
        assertThat(repairRecord.get("labor_hours")).isEqualTo("3.25");
        assertThat(cycles.get(1).get("cycle_no")).isEqualTo(2);
        assertThat(cycles.get(1).get("is_rework")).isEqualTo(true);
        assertThat(cycles.get(1).get("repair_record")).isNull();

        List<Map<String, Object>> acceptances = list(supervisorDetailBody.get("acceptance_records"));
        assertThat(acceptances).hasSize(2);
        assertThat(acceptances.get(0).get("result")).isEqualTo("rejected");
        assertThat(acceptances.get(0).get("rework_reason")).isEqualTo("重新更换密封");
        assertThat(acceptances.get(1).get("result")).isEqualTo("passed");
        assertThat(acceptances.get(1).get("rework_reason")).isNull();

        List<Map<String, Object>> reservations = list(supervisorDetailBody.get("reservations"));
        assertThat(reservations).hasSize(1);
        assertThat(reservations.get(0).get("part_code")).isEqualTo("SP-OIL-001");
        assertThat(reservations.get(0).get("quantity")).isEqualTo("5.00");
        assertThat(reservations.get(0).get("issued_quantity")).isEqualTo("2.00");
        assertThat(reservations.get(0).get("released_quantity")).isEqualTo("1.00");
        assertThat(reservations.get(0).get("returned_quantity")).isEqualTo("1.00");
        assertThat(reservations.get(0).get("unit_price")).isEqualTo("320.00");
        assertThat(reservations.get(0).get("currency")).isEqualTo("CNY");
        assertThat(reservations.get(0).get("created_by")).isEqualTo((int) technician1Id);

        HttpResponse<String> operatorDetail = get("/api/work-orders/" + orderC, operator1Token);
        assertThat(operatorDetail.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", operatorDetail.body());
        Map<String, Object> operatorBody = json(operatorDetail);
        assertThat(operatorBody).doesNotContainKey("repair_cycles");
        assertThat(list(operatorBody.get("source_events"))).hasSize(1);
        assertThat(list(operatorBody.get("source_events")).get(0).keySet())
                .containsExactlyInAnyOrder("source_type", "event_time");
        List<Map<String, Object>> operatorPermits = list(operatorBody.get("safety_permits"));
        assertThat(operatorPermits).hasSize(1);
        assertThat(operatorPermits.get(0).keySet())
                .containsExactlyInAnyOrder("version", "result", "evaluated_at");
        assertThat(operatorPermits.get(0).get("version")).isEqualTo(2);
        assertThat(operatorPermits.get(0).get("result")).isEqualTo("RELEASE");
        List<Map<String, Object>> operatorReservations = list(operatorBody.get("reservations"));
        assertThat(operatorReservations).hasSize(1);
        assertThat(operatorReservations.get(0).keySet()).isEqualTo(RESERVATION_SUMMARY_FIELDS);
        assertThat(operatorDetail.body()).doesNotContain(
                "unit_price", "currency", "320.00", "repair_cycles", "checks", "evidence");

        HttpResponse<String> technicianDetail = get("/api/work-orders/" + orderC, technician1Token);
        assertThat(technicianDetail.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", technicianDetail.body());
        Map<String, Object> technicianBody = json(technicianDetail);
        List<Map<String, Object>> technicianPermits = list(technicianBody.get("safety_permits"));
        assertThat(technicianPermits).hasSize(2);
        for (Map<String, Object> permit : technicianPermits) {
            for (Map<String, Object> check : list(permit.get("checks"))) {
                assertThat(check.keySet()).isEqualTo(PERMIT_CHECK_TECHNICIAN_FIELDS);
                assertThat(check).doesNotContainKey("review_comment");
            }
        }
        assertThat(list(technicianBody.get("repair_cycles"))).hasSize(2);
        assertThat(jsonMapper.writeValueAsString(technicianBody.get("safety_permits")))
                .doesNotContain("review_comment");
        assertThat(technicianDetail.body()).doesNotContain(
                "MySQL 同意", "MySQL 批准停机", "unit_price", "currency", "320.00");

        HttpResponse<String> storekeeperDetail = get("/api/work-orders/" + orderC, storekeeperToken);
        assertThat(storekeeperDetail.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", storekeeperDetail.body());
        Map<String, Object> storekeeperBody = json(storekeeperDetail);
        assertThat(storekeeperBody.keySet())
                .containsExactlyInAnyOrder("id", "order_no", "equipment_id", "equipment_asset_code",
                        "status", "fault_type_code", "assigned_to", "created_at", "updated_at",
                        "reservations");
        assertThat(list(storekeeperBody.get("reservations"))).hasSize(1);
        assertThat(list(storekeeperBody.get("reservations")).get(0).get("unit_price")).isEqualTo("320.00");

        HttpResponse<String> storekeeperMovementOrder = get(
                "/api/work-orders/" + orderB, storekeeperToken);
        assertThat(storekeeperMovementOrder.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", storekeeperMovementOrder.body());
        assertThat(list(json(storekeeperMovementOrder).get("reservations"))).isEmpty();

        HttpResponse<String> emptyDetail = get("/api/work-orders/" + orderA, supervisorToken);
        assertThat(emptyDetail.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", emptyDetail.body());
        Map<String, Object> emptyBody = json(emptyDetail);
        assertThat(emptyBody.get("description")).isEqualTo("MySQL 高温A");
        assertThat(emptyBody.get("status")).isEqualTo("pending_dispatch");
        assertThat(emptyBody.get("assigned_to")).isNull();
        assertThat(emptyBody.get("accepted_at")).isNull();
        assertThat(emptyBody.get("cancel_reason")).isNull();
        assertThat(list(emptyBody.get("source_events"))).hasSize(1);
        assertThat(list(emptyBody.get("source_events")).get(0).get("source_type")).isEqualTo("manual_report");
        assertThat(list(emptyBody.get("source_events")).get(0).get("raw_fault_text")).isEqualTo("MySQL 高温A");
        assertThat(list(emptyBody.get("safety_permits"))).isEmpty();
        assertThat(list(emptyBody.get("repair_cycles"))).isEmpty();
        assertThat(list(emptyBody.get("acceptance_records"))).isEmpty();
        assertThat(list(emptyBody.get("reservations"))).isEmpty();

        HttpResponse<String> cancelledDetail = get("/api/work-orders/" + orderE, operator1Token);
        assertThat(cancelledDetail.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderDetailResponse", cancelledDetail.body());
        assertThat(json(cancelledDetail).get("cancel_reason")).isEqualTo("误报取消");

        HttpResponse<String> subresourcePermits = get(
                "/api/work-orders/" + orderC + "/safety-permits", operator1Token);
        assertThat(subresourcePermits.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("SafetyPermitSummaryResponse", subresourcePermits.body());
        assertThat(json(subresourcePermits).get("latest_version")).isEqualTo(2);
        HttpResponse<String> subresourceReservations = get(
                "/api/work-orders/" + orderC + "/reservations", storekeeperToken);
        assertThat(subresourceReservations.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("ReservationListResponse", subresourceReservations.body());
        assertThat(list(json(subresourceReservations).get("reservations"))).hasSize(1);
    }

    @Test
    void auditLogQueryFiltersPaginatesAndDesensitizesOnRealMySql() throws Exception {
        jdbcTemplate.update("insert into audit_log "
                + "(actor_id, actor_role, action, object_type, object_id, `before`, `after`, trace_id, ip, created_at) "
                + "values (?, 'supervisor', 'work_order.dispatched', 'work_order', 10, "
                + "'{\"status\":\"pending_dispatch\"}', '{\"status\":\"assigned\"}', "
                + "'trace-1', '10.0.0.1', '2026-12-17 01:10:00.000')", supervisorId);
        jdbcTemplate.update("insert into audit_log "
                + "(actor_id, actor_role, action, object_type, object_id, `before`, `after`, trace_id, ip, created_at) "
                + "values (?, 'technician', 'work_order.accepted', 'work_order', 10, "
                + "'{\"status\":\"assigned\",\"password_hash\":\"mysql-hash-secret\"}', "
                + "'{\"status\":\"accepted\",\"token\":\"mysql-token-secret\","
                + "\"nested\":{\"owner_token\":\"mysql-owner-secret\",\"ok\":\"keep\"}}', "
                + "'trace-2', null, '2026-12-17 01:20:00.000')", technician1Id);
        jdbcTemplate.update("insert into audit_log "
                + "(actor_id, actor_role, action, object_type, object_id, `before`, `after`, trace_id, ip, created_at) "
                + "values (?, 'supervisor', 'work_order.closed', 'work_order', 20, null, "
                + "'{\"status\":\"completed\",\"x-internal-token\":\"mysql-internal-secret\","
                + "\"Authorization\":\"Bearer abc.def.ghi\",\"prompt\":\"full prompt text\"}', "
                + "null, '10.0.0.2', '2026-12-17 01:20:00.000')", supervisorId);
        jdbcTemplate.update("insert into audit_log "
                + "(actor_id, actor_role, action, object_type, object_id, `before`, `after`, trace_id, ip, created_at) "
                + "values (null, null, 'auth.login_failed', 'user', null, null, "
                + "'{\"username\":\"ghost\",\"content\":\"mysql-attachment-secret\","
                + "\"note\":\"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signaturevalue\"}', "
                + "'trace-4', '10.0.0.3', '2026-12-17 01:00:00.000')");
        jdbcTemplate.update("insert into audit_log "
                + "(actor_id, actor_role, action, object_type, object_id, `before`, `after`, trace_id, ip, created_at) "
                + "values (?, 'supervisor', 'work_order.dispatched', 'work_order', 10, "
                + "'{\"status\":\"pending_dispatch\"}', '{\"status\":\"assigned\",\"description\":\"正常文本\"}', "
                + "'trace-5', '10.0.0.1', '2026-12-17 01:05:00.000')", supervisorId);

        assertError(get("/api/audit-logs", null), 401, "AUTH_INVALID_CREDENTIALS");
        assertError(get("/api/audit-logs", operator1Token), 403, "FORBIDDEN");
        assertError(get("/api/audit-logs", technician1Token), 403, "FORBIDDEN");
        assertError(get("/api/audit-logs", storekeeperToken), 403, "FORBIDDEN");

        HttpResponse<String> all = get("/api/audit-logs", supervisorToken);
        assertThat(all.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", all.body());
        Map<String, Object> allBody = json(all);
        assertThat(allBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(((Number) allBody.get("total")).longValue()).isEqualTo(5L);
        assertThat(actions(allBody)).containsExactly(
                "work_order.closed", "work_order.accepted", "work_order.dispatched",
                "work_order.dispatched", "auth.login_failed");
        assertThat(createdAtValues(allBody)).containsExactly(
                "2026-12-17T01:20:00Z", "2026-12-17T01:20:00Z", "2026-12-17T01:10:00Z",
                "2026-12-17T01:05:00Z", "2026-12-17T01:00:00Z");
        assertThat(all.body()).doesNotContain(
                "mysql-hash-secret", "mysql-token-secret", "mysql-owner-secret",
                "mysql-internal-secret", "Bearer abc.def.ghi", "full prompt text",
                "mysql-attachment-secret", "eyJhbGciOiJIUzI1NiJ9", "signaturevalue");
        assertThat(all.body()).contains("[REDACTED]");
        Map<String, Object> accepted = itemByAction(allBody, "work_order.accepted");
        assertThat(accepted.get("before")).isNotNull();
        assertThat(map(accepted.get("before")).get("password_hash")).isEqualTo("[REDACTED]");
        assertThat(map(accepted.get("after")).get("token")).isEqualTo("[REDACTED]");
        assertThat(map(map(accepted.get("after")).get("nested")).get("owner_token"))
                .isEqualTo("[REDACTED]");
        assertThat(map(map(accepted.get("after")).get("nested")).get("ok")).isEqualTo("keep");
        Map<String, Object> closed = itemByAction(allBody, "work_order.closed");
        assertThat(closed.get("before")).isNull();
        assertThat(map(closed.get("after")).get("x-internal-token")).isEqualTo("[REDACTED]");
        assertThat(map(closed.get("after")).get("Authorization")).isEqualTo("[REDACTED]");
        assertThat(map(closed.get("after")).get("prompt")).isEqualTo("[REDACTED]");
        Map<String, Object> loginFailed = itemByAction(allBody, "auth.login_failed");
        assertThat(loginFailed.get("before")).isNull();
        assertThat(map(loginFailed.get("after")).get("username")).isEqualTo("ghost");
        assertThat(map(loginFailed.get("after")).get("content")).isEqualTo("[REDACTED]");
        assertThat(map(loginFailed.get("after")).get("note")).isEqualTo("[REDACTED]");
        Map<String, Object> normalDispatched = items(allBody).stream()
                .filter(item -> "work_order.dispatched".equals(item.get("action"))
                        && "2026-12-17T01:05:00Z".equals(item.get("created_at")))
                .findFirst().orElseThrow();
        assertThat(map(normalDispatched.get("after")).get("description")).isEqualTo("正常文本");

        assertThat(actions(json(get("/api/audit-logs?object_type=work_order", supervisorToken))))
                .containsExactly("work_order.closed", "work_order.accepted",
                        "work_order.dispatched", "work_order.dispatched");
        assertThat(actions(json(get("/api/audit-logs?actor_id=" + technician1Id, supervisorToken))))
                .containsExactly("work_order.accepted");
        assertThat(createdAtValues(json(get(
                "/api/audit-logs?action=work_order.dispatched", supervisorToken))))
                .containsExactly("2026-12-17T01:10:00Z", "2026-12-17T01:05:00Z");
        assertThat(createdAtValues(json(get(
                "/api/audit-logs?from=2026-12-17T01:05:00Z&to=2026-12-17T01:20:00Z", supervisorToken))))
                .containsExactly("2026-12-17T01:10:00Z", "2026-12-17T01:05:00Z");
        HttpResponse<String> offsetFrom = get(
                "/api/audit-logs?from=2026-12-17T09:10:00%2B08:00", supervisorToken);
        assertThat(offsetFrom.statusCode()).isEqualTo(200);
        assertThat(createdAtValues(json(offsetFrom))).containsExactly(
                "2026-12-17T01:20:00Z", "2026-12-17T01:20:00Z", "2026-12-17T01:10:00Z");
        assertThat(((Number) json(offsetFrom).get("total")).longValue()).isEqualTo(3L);

        HttpResponse<String> pageTwo = get("/api/audit-logs?page=2&size=2", supervisorToken);
        assertThat(pageTwo.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", pageTwo.body());
        assertThat(createdAtValues(json(pageTwo))).containsExactly(
                "2026-12-17T01:10:00Z", "2026-12-17T01:05:00Z");
        assertThat(json(pageTwo).get("page")).isEqualTo(2);
        assertThat(json(pageTwo).get("size")).isEqualTo(2);
        assertThat(((Number) json(pageTwo).get("total")).longValue()).isEqualTo(5L);
        HttpResponse<String> beyond = get("/api/audit-logs?page=9&size=2", supervisorToken);
        assertThat(beyond.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", beyond.body());
        assertThat(actions(json(beyond))).isEmpty();
        assertThat(((Number) json(beyond).get("total")).longValue()).isEqualTo(5L);

        assertError(get("/api/audit-logs?from=bad", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/audit-logs?object_id=abc", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/audit-logs?size=101", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/audit-logs?foo=bar", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/audit-logs?from=2026-12-17T02:00:00Z&to=2026-12-17T01:00:00Z",
                supervisorToken), 400, "VALIDATION_ERROR");
    }

    private long insertCompletedOrder(long equipmentId, long partId, long movementOrderId) {
        jdbcTemplate.update("insert into work_order "
                        + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                        + "priority, status, title, description, is_downtime, reporter_id, assigned_to, "
                        + "assigned_by, assigned_at, accepted_at, start_repair_at, submit_acceptance_at, "
                        + "first_submitted_at, accepted_acceptance_at, closed_at, closed_by, dedup_key, "
                        + "created_at, updated_at) "
                        + "values ('WO-MYSQL-9003', ?, 'air_compressor', 'C', 'alarm', 'oil_leak', 'high', "
                        + "'completed', 'C 空压机漏油', 'MySQL 漏油', 1, ?, ?, ?, "
                        + "'2026-12-17 01:10:00.000', '2026-12-17 01:15:00.000', "
                        + "'2026-12-17 01:15:00.000', '2026-12-17 01:20:00.000', "
                        + "'2026-12-17 01:20:00.000', '2026-12-17 01:25:00.000', "
                        + "'2026-12-17 01:30:00.000', ?, 'mysql:cp01-003:oil_leak', "
                        + "'2026-12-17 01:10:00.000', '2026-12-17 01:30:00.000')",
                equipmentId, operator1Id, technician1Id, supervisorId, supervisorId);
        long orderId = orderId("WO-MYSQL-9003");

        String alarmUuid = "33333333-3333-4333-8333-333333333333";
        jdbcTemplate.update("insert into equipment_event "
                        + "(equipment_id, source_type, source_event_id, event_type, occurred_at, payload, "
                        + "payload_hash, received_at, created_at) "
                        + "values (?, 'alarm', ?, 'alarm', '2026-12-17 01:10:00.000', "
                        + "'{\"alarm_code\":\"E045\",\"raw_fault_text\":\"MySQL 高温报警\"}', ?, "
                        + "'2026-12-17 01:10:00.000', '2026-12-17 01:10:00.000')",
                equipmentId, alarmUuid, "c".repeat(64));
        Long eventId = jdbcTemplate.queryForObject(
                "select id from equipment_event where source_event_id = ?", Long.class, alarmUuid);
        jdbcTemplate.update("insert into work_order_source_event "
                        + "(work_order_id, equipment_event_id, source_type, source_event_id, event_type, "
                        + "event_time, payload_hash, dedup_review_status, dedup_review_reason, reviewed_by, "
                        + "reviewed_at, review_comment, created_at) "
                        + "values (?, ?, 'alarm', ?, 'alarm', '2026-12-17 01:10:00.000', ?, "
                        + "'resolved_separate', 'content_conflict', ?, '2026-12-17 01:20:00.000', "
                        + "'MySQL 裁决意见', '2026-12-17 01:20:00.000')",
                orderId, eventId, alarmUuid, "c".repeat(64), supervisorId);

        jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, created_at) "
                        + "values (?, 1, 'full', 'HOLD', '2026-12-17 01:15:00.000', ?, "
                        + "'2026-12-17 01:15:00.000')", orderId, technician1Id);
        long permit1 = jdbcTemplate.queryForObject(
                "select id from safety_permit where work_order_id = ? and version = 1", Long.class, orderId);
        jdbcTemplate.update("insert into safety_permit_check "
                        + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                        + "submitted_at, reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
                        + "values (?, 'loto', 'blocking', 1, 'satisfied', 'MySQL 已挂牌', ?, "
                        + "'2026-12-17 01:15:00.000', null, null, null, '2026-12-17 01:15:00.000', "
                        + "'2026-12-17 01:15:00.000')", permit1, technician1Id);
        jdbcTemplate.update("insert into safety_permit_check "
                        + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                        + "submitted_at, reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
                        + "values (?, 'shutdown_window', 'approval', 1, 'pending', null, null, null, "
                        + "null, null, null, '2026-12-17 01:15:00.000', '2026-12-17 01:15:00.000')", permit1);

        jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, created_at) "
                        + "values (?, 2, 'full', 'RELEASE', '2026-12-17 01:20:00.000', ?, "
                        + "'2026-12-17 01:20:00.000')", orderId, supervisorId);
        long permit2 = jdbcTemplate.queryForObject(
                "select id from safety_permit where work_order_id = ? and version = 2", Long.class, orderId);
        jdbcTemplate.update("insert into safety_permit_check "
                        + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                        + "submitted_at, reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
                        + "values (?, 'loto', 'blocking', 1, 'satisfied', 'MySQL 已挂牌', ?, "
                        + "'2026-12-17 01:15:00.000', ?, '2026-12-17 01:20:00.000', 'MySQL 同意', "
                        + "'2026-12-17 01:20:00.000', '2026-12-17 01:20:00.000')",
                permit2, technician1Id, supervisorId);
        jdbcTemplate.update("insert into safety_permit_check "
                        + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                        + "submitted_at, reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
                        + "values (?, 'shutdown_window', 'approval', 1, 'approved', null, null, null, ?, "
                        + "'2026-12-17 01:20:00.000', 'MySQL 批准停机', '2026-12-17 01:20:00.000', "
                        + "'2026-12-17 01:20:00.000')", permit2, supervisorId);

        jdbcTemplate.update("insert into repair_cycle "
                        + "(work_order_id, cycle_no, started_at, ended_at, pause_seconds, is_rework, created_at) "
                        + "values (?, 1, '2026-12-17 01:15:00.000', '2026-12-17 01:20:00.000', 60, 0, "
                        + "'2026-12-17 01:15:00.000')", orderId);
        long cycle1 = jdbcTemplate.queryForObject(
                "select id from repair_cycle where work_order_id = ? and cycle_no = 1", Long.class, orderId);
        jdbcTemplate.update("insert into repair_record "
                        + "(work_order_id, repair_cycle_id, cause, measures, test_result, labor_hours, "
                        + "submitted_by, submitted_at, created_at, updated_at) "
                        + "values (?, ?, 'MySQL 漏油原因', '更换密封', '无泄漏', 3.25, ?, "
                        + "'2026-12-17 01:20:00.000', '2026-12-17 01:20:00.000', '2026-12-17 01:20:00.000')",
                orderId, cycle1, technician1Id);
        jdbcTemplate.update("insert into repair_cycle "
                        + "(work_order_id, cycle_no, started_at, ended_at, pause_seconds, is_rework, created_at) "
                        + "values (?, 2, '2026-12-17 01:20:00.000', '2026-12-17 01:25:00.000', 0, 1, "
                        + "'2026-12-17 01:20:00.000')", orderId);
        long cycle2 = jdbcTemplate.queryForObject(
                "select id from repair_cycle where work_order_id = ? and cycle_no = 2", Long.class, orderId);
        jdbcTemplate.update("insert into acceptance_record "
                        + "(work_order_id, repair_cycle_id, result, comment, rework_reason, accepted_by, "
                        + "accepted_at, created_at) "
                        + "values (?, ?, 'rejected', '仍有渗漏', '重新更换密封', ?, "
                        + "'2026-12-17 01:20:00.000', '2026-12-17 01:20:00.000')",
                orderId, cycle1, operator1Id);
        jdbcTemplate.update("insert into acceptance_record "
                        + "(work_order_id, repair_cycle_id, result, comment, rework_reason, accepted_by, "
                        + "accepted_at, created_at) "
                        + "values (?, ?, 'passed', '验收通过', null, ?, "
                        + "'2026-12-17 01:25:00.000', '2026-12-17 01:25:00.000')",
                orderId, cycle2, operator1Id);

        jdbcTemplate.update("insert into spare_part_reservation "
                        + "(work_order_id, part_id, quantity, issued_quantity, released_quantity, "
                        + "returned_quantity, status, created_by, created_at, updated_at) "
                        + "values (?, ?, 5.00, 2.00, 1.00, 1.00, 'partially_issued', ?, "
                        + "'2026-12-17 01:10:00.000', '2026-12-17 01:20:00.000')",
                orderId, partId, technician1Id);
        Long reservationId = jdbcTemplate.queryForObject(
                "select id from spare_part_reservation where work_order_id = ?", Long.class, orderId);
        jdbcTemplate.update("insert into stock_movement "
                        + "(part_id, work_order_id, reservation_id, `type`, quantity, operator_id, note, created_at) "
                        + "values (?, ?, ?, 'issue', 2.00, ?, 'MySQL 发料', '2026-12-17 01:15:00.000')",
                partId, orderId, reservationId, storekeeperId);
        jdbcTemplate.update("insert into stock_movement "
                        + "(part_id, work_order_id, reservation_id, `type`, quantity, operator_id, note, created_at) "
                        + "values (?, ?, null, 'issue', 1.00, ?, 'MySQL 无预占流水', '2026-12-17 01:10:00.000')",
                partId, movementOrderId, storekeeperId);
        return orderId;
    }

    private long insertAssignedOrder(long equipmentId) {
        jdbcTemplate.update("insert into work_order "
                        + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                        + "priority, status, title, description, is_downtime, reporter_id, assigned_to, "
                        + "assigned_by, assigned_at, dedup_key, created_at, updated_at) "
                        + "values ('WO-MYSQL-9004', ?, 'air_compressor', 'A', 'manual_report', 'noise', "
                        + "'medium', 'assigned', 'D 异响', null, 0, ?, ?, ?, "
                        + "'2026-12-17 01:15:00.000', 'mysql:cp01-001:noise', "
                        + "'2026-12-17 01:15:00.000', '2026-12-17 01:15:00.000')",
                equipmentId, technician1Id, technician1Id, supervisorId);
        return orderId("WO-MYSQL-9004");
    }

    private long insertCancelledOrder(long equipmentId) {
        jdbcTemplate.update("insert into work_order "
                        + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                        + "priority, status, title, description, is_downtime, reporter_id, cancel_reason, "
                        + "dedup_key, created_at, updated_at) "
                        + "values ('WO-MYSQL-9005', ?, 'air_compressor', 'C', 'manual_report', 'low_pressure', "
                        + "'high', 'cancelled', 'E 低压', '误报', 0, ?, '误报取消', "
                        + "'mysql:cp01-003:low_pressure', '2026-12-17 01:20:00.000', "
                        + "'2026-12-17 01:20:00.000')",
                equipmentId, operator1Id);
        return orderId("WO-MYSQL-9005");
    }

    private String reportBody(long equipmentId, String faultTypeCode, String description) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", false);
        return jsonMapper.writeValueAsString(body);
    }

    private void insertUser(String username, String displayName, String role, String workshop) {
        jdbcTemplate.update("insert into `user` "
                        + "(username, password_hash, display_name, role, workshop, enabled) "
                        + "select ?, password_hash, ?, ?, ?, 1 from `user` where username = 'technician1'",
                username, displayName, role, workshop);
    }

    private void cleanupBusinessRows() {
        jdbcTemplate.update("delete from acceptance_record");
        jdbcTemplate.update("delete from stock_movement");
        jdbcTemplate.update("delete from spare_part_reservation");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");
        jdbcTemplate.update("delete from repair_record");
        jdbcTemplate.update("delete from repair_cycle");
        jdbcTemplate.update("delete from work_order_pause");
        jdbcTemplate.update("delete from safety_permit_check");
        jdbcTemplate.update("delete from safety_permit");
        jdbcTemplate.update("delete from work_order_source_event");
        jdbcTemplate.update("delete from work_order_status_history");
        jdbcTemplate.update("delete from downtime_work_order");
        jdbcTemplate.update("delete from downtime");
        jdbcTemplate.update("delete from equipment_event");
        jdbcTemplate.update("delete from idempotency_record");
        jdbcTemplate.update("delete from audit_log");
        jdbcTemplate.update("delete from work_order");
        jdbcTemplate.update("delete from work_order_no_seq");
        jdbcTemplate.update("delete from `user` where username in ('operator2', 'technician2')");
        jdbcTemplate.update("update equipment set status = 'running'");
    }

    private long userId(String username) {
        Long id = jdbcTemplate.queryForObject("select id from `user` where username = ?", Long.class, username);
        return id == null ? 0L : id;
    }

    private long equipmentId(String assetCode) {
        Long id = jdbcTemplate.queryForObject(
                "select id from equipment where asset_code = ?", Long.class, assetCode);
        return id == null ? 0L : id;
    }

    private long sparePartId(String partCode) {
        Long id = jdbcTemplate.queryForObject(
                "select id from spare_part where part_code = ?", Long.class, partCode);
        return id == null ? 0L : id;
    }

    private long orderId(String orderNo) {
        Long id = jdbcTemplate.queryForObject(
                "select id from work_order where order_no = ?", Long.class, orderNo);
        return id == null ? 0L : id;
    }

    private String nextKey(String prefix) {
        return prefix + "-" + String.format("%04d", keySequence.incrementAndGet());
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

    private HttpResponse<String> postJson(String path, String body, String bearerToken,
                                          String idempotencyKey) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(body));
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
        return items(pageBody).stream()
                .map(item -> ((Number) item.get("id")).longValue())
                .toList();
    }

    private List<String> actions(Map<String, Object> pageBody) {
        return items(pageBody).stream()
                .map(item -> (String) item.get("action"))
                .toList();
    }

    private List<String> createdAtValues(Map<String, Object> pageBody) {
        return items(pageBody).stream()
                .map(item -> (String) item.get("created_at"))
                .toList();
    }

    private Map<String, Object> itemByAction(Map<String, Object> pageBody, String action) {
        return items(pageBody).stream()
                .filter(item -> action.equals(item.get("action")))
                .findFirst()
                .orElseThrow();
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

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }
}
