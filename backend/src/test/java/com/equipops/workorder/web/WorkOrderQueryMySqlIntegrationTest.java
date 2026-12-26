package com.equipops.workorder.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.shared.security.Role;
import com.equipops.testsupport.MySqlTestSupport;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.JsonAssertions;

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
class WorkOrderQueryMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-17T01:05:00Z");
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

    @Autowired
    private MutableClock clock;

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
        seedDatabase();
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
        long oilPartId = partId("SP-OIL-001");

        HttpResponse<String> createdA = postJson("/api/work-orders",
                reportBody(equipmentA, "overheat", "MySQL 高温A"), operator1Token, nextKey("mysql-q-a"));
        assertThat(createdA.statusCode()).isEqualTo(201);
        long orderA = longValue(json(createdA), "work_order_id");
        assertThat(json(createdA).get("status")).isEqualTo("pending_dispatch");

        clock.setInstant(T1);
        HttpResponse<String> createdB = postJson("/api/work-orders",
                reportBody(equipmentW2, "noise", "MySQL 噪声B"), operator2Token, nextKey("mysql-q-b"));
        assertThat(createdB.statusCode()).isEqualTo(201);
        long orderB = longValue(json(createdB), "work_order_id");

        long orderC = insertCompletedOrder(equipmentC, oilPartId, orderB);
        long orderD = insertAssignedOrder(equipmentA);
        long orderE = insertCancelledOrder(equipmentC);

        HttpResponse<String> supervisorPage = get("/api/work-orders", supervisorToken);
        Map<String, Object> supervisorBody = assertJson(supervisorPage, 200, "WorkOrderListResponse");
        assertThat(ids(supervisorBody))
                .containsExactly(orderE, orderD, orderC, orderB, orderA);
        assertThat(supervisorBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        JsonAssertions.assertFields(supervisorBody, "total", 5L, "page", 1, "size", 20);

        HttpResponse<String> secondPage = get("/api/work-orders?page=2&size=2", supervisorToken);
        Map<String, Object> secondPageBody = assertJson(secondPage, 200, "WorkOrderListResponse");
        assertThat(ids(secondPageBody)).containsExactly(orderC, orderB);
        JsonAssertions.assertFields(secondPageBody, "page", 2, "size", 2, "total", 5L);
        HttpResponse<String> beyond = get("/api/work-orders?page=9&size=2", supervisorToken);
        Map<String, Object> beyondBody = assertJson(beyond, 200, "WorkOrderListResponse");
        assertThat(ids(beyondBody)).isEmpty();
        JsonAssertions.assertFields(beyondBody, "total", 5L);

        assertThat(ids(json(get("/api/work-orders", operator1Token))))
                .containsExactly(orderE, orderD, orderC, orderA);
        assertThat(ids(json(get("/api/work-orders", operator2Token))))
                .containsExactly(orderB);
        assertThat(ids(json(get("/api/work-orders", technician1Token))))
                .containsExactly(orderD, orderC);
        assertThat(ids(json(get("/api/work-orders", technician2Token)))).isEmpty();
        HttpResponse<String> storekeeperList = get("/api/work-orders", storekeeperToken);
        OpenApiSchemaValidator.validate("WorkOrderListResponse", storekeeperList.body());
        Map<String, Object> storekeeperListBody = json(storekeeperList);
        assertThat(ids(storekeeperListBody)).containsExactly(orderC, orderB);
        assertThat(mapList(storekeeperListBody.get("items")))
                .allSatisfy(item -> assertThat(item.keySet()).isEqualTo(BASIC_STOREKEEPER_FIELDS));

        assertFilteredIds("status=assigned", orderD);
        assertFilteredIds("equipment_id=" + equipmentA, orderD, orderA);
        assertFilteredIds("assigned_to=" + technician1Id, orderD, orderC);
        assertFilteredIds("fault_type_code=noise", orderD, orderB);
        assertFilteredIds("sla_class=A", orderD, orderA);
        HttpResponse<String> noMatch = get("/api/work-orders?fault_type_code=none", supervisorToken);
        Map<String, Object> noMatchBody = assertJson(noMatch, 200, "WorkOrderListResponse");
        assertThat(ids(noMatchBody)).isEmpty();
        assertThat(longValue(noMatchBody, "total")).isZero();

        assertError(get("/api/work-orders?status=bad", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders?page=0", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders?size=101", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders?page=1&page=2", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/work-orders/" + orderC, null), 401, "AUTH_INVALID_CREDENTIALS");
        assertError(get("/api/work-orders/" + orderC, operator2Token), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/" + orderC, technician2Token), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/" + orderA, storekeeperToken), 404, "NOT_FOUND");

        HttpResponse<String> supervisorDetail = get("/api/work-orders/" + orderC, supervisorToken);
        Map<String, Object> supervisorDetailBody = assertJson(
                supervisorDetail, 200, "WorkOrderDetailResponse");
        JsonAssertions.assertFields(supervisorDetailBody,
                "order_no", "WO-MYSQL-9003", "equipment_asset_code", "CP-01-003",
                "workshop", "workshop_1", "fault_type_name", "润滑油泄漏",
                "description", "MySQL 漏油", "is_downtime", true, "status", "completed",
                "assigned_at", "2026-12-17T01:10:00Z", "accepted_at", "2026-12-17T01:15:00Z",
                "start_repair_at", "2026-12-17T01:15:00Z",
                "submit_acceptance_at", "2026-12-17T01:20:00Z",
                "first_submitted_at", "2026-12-17T01:20:00Z",
                "accepted_acceptance_at", "2026-12-17T01:25:00Z",
                "closed_at", "2026-12-17T01:30:00Z",
                "created_at", "2026-12-17T01:10:00Z", "updated_at", "2026-12-17T01:30:00Z");
        assertThat(supervisorDetailBody).doesNotContainKeys(
                "attachments", "transfers", "ai_runs", "ai_reviews", "notifications", "audit_logs",
                "active_dedup_key", "dedup_key", "due_response_at", "due_resolve_at",
                "response_sla_result", "resolve_sla_result");

        List<Map<String, Object>> sourceEvents = mapList(supervisorDetailBody.get("source_events"));
        assertThat(sourceEvents).hasSize(1);
        JsonAssertions.assertFields(sourceEvents.get(0),
                "source_type", "alarm", "event_time", "2026-12-17T01:10:00Z",
                "source_fault_code", "E045", "raw_fault_text", "MySQL 高温报警",
                "dedup_review_status", "resolved_separate",
                "dedup_review_reason", "content_conflict", "reviewed_by", supervisorId,
                "review_comment", "MySQL 裁决意见");

        List<Map<String, Object>> permits = mapList(supervisorDetailBody.get("safety_permits"));
        assertThat(permits).hasSize(2);
        JsonAssertions.assertFields(permits.get(0), "version", 1, "result", "HOLD");
        JsonAssertions.assertFields(permits.get(1), "version", 2, "result", "RELEASE");
        Map<String, Object> approvalCheck = mapList(permits.get(1).get("checks")).stream()
                .filter(check -> "shutdown_window".equals(check.get("check_code")))
                .findFirst().orElseThrow();
        JsonAssertions.assertFields(approvalCheck, "review_comment", "MySQL 批准停机");

        List<Map<String, Object>> cycles = mapList(supervisorDetailBody.get("repair_cycles"));
        assertThat(cycles).hasSize(2);
        JsonAssertions.assertFields(cycles.get(0), "cycle_no", 1, "pause_seconds", 60L);
        Map<String, Object> repairRecord = map(cycles.get(0).get("repair_record"));
        JsonAssertions.assertFields(repairRecord, "cause", "MySQL 漏油原因", "labor_hours", "3.25");
        JsonAssertions.assertFields(cycles.get(1), "cycle_no", 2, "is_rework", true, "repair_record", null);

        List<Map<String, Object>> acceptances = mapList(supervisorDetailBody.get("acceptance_records"));
        assertThat(acceptances).hasSize(2);
        JsonAssertions.assertFields(acceptances.get(0), "result", "rejected", "rework_reason", "重新更换密封");
        JsonAssertions.assertFields(acceptances.get(1), "result", "passed", "rework_reason", null);

        List<Map<String, Object>> reservations = mapList(supervisorDetailBody.get("reservations"));
        assertThat(reservations).hasSize(1);
        JsonAssertions.assertFields(reservations.get(0),
                "part_code", "SP-OIL-001", "quantity", "5.00",
                "issued_quantity", "2.00", "released_quantity", "1.00",
                "returned_quantity", "1.00", "unit_price", "320.00",
                "currency", "CNY", "created_by", technician1Id);

        HttpResponse<String> operatorDetail = get("/api/work-orders/" + orderC, operator1Token);
        Map<String, Object> operatorBody = assertJson(operatorDetail, 200, "WorkOrderDetailResponse");
        assertThat(operatorBody).doesNotContainKey("repair_cycles");
        assertThat(mapList(operatorBody.get("source_events"))).hasSize(1);
        assertThat(mapList(operatorBody.get("source_events")).get(0).keySet())
                .containsExactlyInAnyOrder("source_type", "event_time");
        List<Map<String, Object>> operatorPermits = mapList(operatorBody.get("safety_permits"));
        assertThat(operatorPermits).hasSize(1);
        assertThat(operatorPermits.get(0).keySet())
                .containsExactlyInAnyOrder("version", "result", "evaluated_at");
        JsonAssertions.assertFields(operatorPermits.get(0), "version", 2, "result", "RELEASE");
        List<Map<String, Object>> operatorReservations = mapList(operatorBody.get("reservations"));
        assertThat(operatorReservations).hasSize(1);
        assertThat(operatorReservations.get(0).keySet()).isEqualTo(RESERVATION_SUMMARY_FIELDS);
        assertThat(operatorDetail.body()).doesNotContain(
                "unit_price", "currency", "320.00", "repair_cycles", "checks", "evidence");

        HttpResponse<String> technicianDetail = get("/api/work-orders/" + orderC, technician1Token);
        Map<String, Object> technicianBody = assertJson(technicianDetail, 200, "WorkOrderDetailResponse");
        List<Map<String, Object>> technicianPermits = mapList(technicianBody.get("safety_permits"));
        assertThat(technicianPermits).hasSize(2);
        for (Map<String, Object> permit : technicianPermits) {
            for (Map<String, Object> check : mapList(permit.get("checks"))) {
                assertThat(check.keySet()).isEqualTo(PERMIT_CHECK_TECHNICIAN_FIELDS);
                assertThat(check).doesNotContainKey("review_comment");
            }
        }
        assertThat(mapList(technicianBody.get("repair_cycles"))).hasSize(2);
        assertThat(jsonMapper.writeValueAsString(technicianBody.get("safety_permits")))
                .doesNotContain("review_comment");
        assertThat(technicianDetail.body()).doesNotContain(
                "MySQL 同意", "MySQL 批准停机", "unit_price", "currency", "320.00");

        HttpResponse<String> storekeeperDetail = get("/api/work-orders/" + orderC, storekeeperToken);
        Map<String, Object> storekeeperBody = assertJson(
                storekeeperDetail, 200, "WorkOrderDetailResponse");
        assertThat(storekeeperBody.keySet())
                .containsExactlyInAnyOrder("id", "order_no", "equipment_id", "equipment_asset_code",
                        "status", "fault_type_code", "assigned_to", "created_at", "updated_at",
                        "reservations");
        assertThat(mapList(storekeeperBody.get("reservations"))).hasSize(1);
        assertThat(mapList(storekeeperBody.get("reservations")).get(0).get("unit_price")).isEqualTo("320.00");

        HttpResponse<String> storekeeperMovementOrder = get(
                "/api/work-orders/" + orderB, storekeeperToken);
        Map<String, Object> storekeeperMovementBody = assertJson(
                storekeeperMovementOrder, 200, "WorkOrderDetailResponse");
        assertThat(mapList(storekeeperMovementBody.get("reservations"))).isEmpty();

        HttpResponse<String> emptyDetail = get("/api/work-orders/" + orderA, supervisorToken);
        Map<String, Object> emptyBody = assertJson(emptyDetail, 200, "WorkOrderDetailResponse");
        JsonAssertions.assertFields(emptyBody,
                "description", "MySQL 高温A", "status", "pending_dispatch",
                "assigned_to", null, "accepted_at", null, "cancel_reason", null);
        assertThat(mapList(emptyBody.get("source_events"))).hasSize(1);
        JsonAssertions.assertFields(mapList(emptyBody.get("source_events")).get(0),
                "source_type", "manual_report", "raw_fault_text", "MySQL 高温A");
        assertThat(mapList(emptyBody.get("safety_permits"))).isEmpty();
        assertThat(mapList(emptyBody.get("repair_cycles"))).isEmpty();
        assertThat(mapList(emptyBody.get("acceptance_records"))).isEmpty();
        assertThat(mapList(emptyBody.get("reservations"))).isEmpty();

        HttpResponse<String> cancelledDetail = get("/api/work-orders/" + orderE, operator1Token);
        JsonAssertions.assertFields(assertJson(cancelledDetail, 200, "WorkOrderDetailResponse"),
                "cancel_reason", "误报取消");

        HttpResponse<String> subresourcePermits = get(
                "/api/work-orders/" + orderC + "/safety-permits", operator1Token);
        JsonAssertions.assertFields(assertJson(subresourcePermits, 200, "SafetyPermitSummaryResponse"),
                "latest_version", 2);
        HttpResponse<String> subresourceReservations = get(
                "/api/work-orders/" + orderC + "/reservations", storekeeperToken);
        assertThat(mapList(assertJson(
                subresourceReservations, 200, "ReservationListResponse").get("reservations")))
                .hasSize(1);
    }

    @Test
    void workshopScopeUsesExactCodeComparisonOnRealMySql() throws Exception {
        long equipmentA = equipmentId("CP-01-001");
        long order = insertAssignedOrder(equipmentA);
        jdbcTemplate.update("update work_order set reporter_id = ?, assigned_to = ? where id = ?",
                technician1Id, technician2Id, order);

        Map<String, Object> canonical = assertJson(get("/api/work-orders", operator1Token), 200,
                "WorkOrderListResponse");
        assertThat(ids(canonical)).containsExactly(order);
        assertJson(get("/api/work-orders/" + order, operator1Token), 200, "WorkOrderDetailResponse");

        for (String variant : List.of("WORKSHOP_1", "workshop_1 ", "wórkshop_1")) {
            assertThat(workshopClaimIsInvisible(variant, order))
                    .as("workshop claim variant %s must not match exact code", variant)
                    .isTrue();
        }
    }

    private boolean workshopClaimIsInvisible(String workshopClaim, long order) throws Exception {
        String variantUser = "operator_ws_" + Math.abs(workshopClaim.hashCode());
        jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            try (java.sql.Statement statement = connection.createStatement()) {
                statement.execute("SET FOREIGN_KEY_CHECKS=0");
                statement.executeUpdate("insert into `user` "
                        + "(username, password_hash, display_name, role, workshop, enabled) "
                        + "select '" + variantUser + "', password_hash, '车间变体用户', 'operator', '"
                        + workshopClaim.replace("'", "''") + "', 1 from `user` where username = 'technician1'");
                statement.execute("SET FOREIGN_KEY_CHECKS=1");
            }
            return null;
        });
        long variantUserId = userId(variantUser);
        String variantToken = token(variantUserId, variantUser, Role.OPERATOR, workshopClaim);
        Map<String, Object> list = assertJson(get("/api/work-orders", variantToken), 200,
                "WorkOrderListResponse");
        assertThat(ids(list)).isEmpty();
        assertThat(longValue(list, "total")).isZero();
        return get("/api/work-orders/" + order, variantToken).statusCode() == 404;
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
        Map<String, Object> allBody = assertJson(all, 200, "AuditLogListResponse");
        assertThat(allBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        JsonAssertions.assertFields(allBody, "total", 5L);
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
        JsonAssertions.assertFields(map(accepted.get("before")), "password_hash", "[REDACTED]");
        Map<String, Object> acceptedAfter = map(accepted.get("after"));
        JsonAssertions.assertFields(acceptedAfter, "token", "[REDACTED]");
        Map<String, Object> nested = map(acceptedAfter.get("nested"));
        JsonAssertions.assertFields(nested, "owner_token", "[REDACTED]", "ok", "keep");
        Map<String, Object> closed = itemByAction(allBody, "work_order.closed");
        assertThat(closed).containsEntry("before", null);
        JsonAssertions.assertFields(map(closed.get("after")),
                "x-internal-token", "[REDACTED]", "Authorization", "[REDACTED]",
                "prompt", "[REDACTED]");
        Map<String, Object> loginFailed = itemByAction(allBody, "auth.login_failed");
        assertThat(loginFailed).containsEntry("before", null);
        JsonAssertions.assertFields(map(loginFailed.get("after")),
                "username", "ghost", "content", "[REDACTED]", "note", "[REDACTED]");
        Map<String, Object> normalDispatched = mapList(allBody.get("items")).stream()
                .filter(item -> "work_order.dispatched".equals(item.get("action"))
                        && "2026-12-17T01:05:00Z".equals(item.get("created_at")))
                .findFirst().orElseThrow();
        JsonAssertions.assertFields(map(normalDispatched.get("after")), "description", "正常文本");

        assertThat(auditActions("?object_type=work_order"))
                .containsExactly("work_order.closed", "work_order.accepted",
                        "work_order.dispatched", "work_order.dispatched");
        assertThat(auditActions("?actor_id=" + technician1Id))
                .containsExactly("work_order.accepted");
        assertThat(auditCreatedAt("?action=work_order.dispatched"))
                .containsExactly("2026-12-17T01:10:00Z", "2026-12-17T01:05:00Z");
        assertThat(auditCreatedAt("?from=2026-12-17T01:05:00Z&to=2026-12-17T01:20:00Z"))
                .containsExactly("2026-12-17T01:10:00Z", "2026-12-17T01:05:00Z");
        HttpResponse<String> offsetFrom = get(
                "/api/audit-logs?from=2026-12-17T09:10:00%2B08:00", supervisorToken);
        assertThat(offsetFrom.statusCode()).isEqualTo(200);
        Map<String, Object> offsetBody = json(offsetFrom);
        assertThat(createdAtValues(offsetBody)).containsExactly(
                "2026-12-17T01:20:00Z", "2026-12-17T01:20:00Z", "2026-12-17T01:10:00Z");
        JsonAssertions.assertFields(offsetBody, "total", 3L);

        HttpResponse<String> pageTwo = get("/api/audit-logs?page=2&size=2", supervisorToken);
        Map<String, Object> pageTwoBody = assertJson(pageTwo, 200, "AuditLogListResponse");
        assertThat(createdAtValues(pageTwoBody)).containsExactly(
                "2026-12-17T01:10:00Z", "2026-12-17T01:05:00Z");
        JsonAssertions.assertFields(pageTwoBody, "page", 2, "size", 2, "total", 5L);
        HttpResponse<String> beyond = get("/api/audit-logs?page=9&size=2", supervisorToken);
        Map<String, Object> beyondBody = assertJson(beyond, 200, "AuditLogListResponse");
        assertThat(actions(beyondBody)).isEmpty();
        JsonAssertions.assertFields(beyondBody, "total", 5L);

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

    @Override
    protected Map<String, Object> assertError(HttpResponse<String> response, int expectedStatus,
                                              String expectedCode) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expectedStatus);
        OpenApiSchemaValidator.validate("ErrorResponse", response.body());
        Map<String, Object> body = json(response);
        assertThat(body.get("code")).isEqualTo(expectedCode);
        return body;
    }

    private Map<String, Object> assertJson(HttpResponse<String> response, int status, String schema) {
        assertThat(response.statusCode()).isEqualTo(status);
        OpenApiSchemaValidator.validate(schema, response.body());
        return json(response);
    }

    private void assertFilteredIds(String query, Long... expectedIds) throws Exception {
        assertThat(ids(json(get("/api/work-orders?" + query, supervisorToken))))
                .containsExactly(expectedIds);
    }

    private List<String> auditActions(String query) throws Exception {
        return actions(json(get("/api/audit-logs" + query, supervisorToken)));
    }

    private List<String> auditCreatedAt(String query) throws Exception {
        return createdAtValues(json(get("/api/audit-logs" + query, supervisorToken)));
    }

    private List<Long> ids(Map<String, Object> pageBody) {
        return mapList(pageBody.get("items")).stream()
                .map(item -> longValue(item, "id"))
                .toList();
    }

    private List<String> actions(Map<String, Object> pageBody) {
        return mapList(pageBody.get("items")).stream()
                .map(item -> (String) item.get("action"))
                .toList();
    }

    private List<String> createdAtValues(Map<String, Object> pageBody) {
        return mapList(pageBody.get("items")).stream()
                .map(item -> (String) item.get("created_at"))
                .toList();
    }

    private Map<String, Object> itemByAction(Map<String, Object> pageBody, String action) {
        return mapList(pageBody.get("items")).stream()
                .filter(item -> action.equals(item.get("action")))
                .findFirst()
                .orElseThrow();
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
