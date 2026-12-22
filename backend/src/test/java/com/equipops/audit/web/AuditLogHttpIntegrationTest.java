package com.equipops.audit.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Instant;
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

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.QueryIntegrationTestConfig;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-audit-query-jwt-secret-at-least-32-bytes"
        })
@Import(QueryIntegrationTestConfig.class)
class AuditLogHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final Instant A0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant A1 = Instant.parse("2026-12-17T01:05:00Z");
    private static final Instant A2 = Instant.parse("2026-12-17T01:10:00Z");
    private static final Instant A3 = Instant.parse("2026-12-17T01:15:00Z");
    private static final Instant A4 = Instant.parse("2026-12-17T01:20:00Z");
    private static final Instant A5 = Instant.parse("2026-12-17T01:25:00Z");
    private static final Set<String> AUDIT_LOG_FIELDS = Set.of(
            "id", "actor_id", "actor_role", "action", "object_type", "object_id", "before", "after",
            "trace_id", "ip", "created_at");

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operatorId;
    private long technicianId;
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String technicianToken;
    private String supervisorToken;
    private String storekeeperToken;

    @BeforeEach
    void resetData() {
        clock.setInstant(A0);
        userRepository.clear();
        auditRecorder.clear();
        operatorId = addUser("operator1", "操作工", Role.OPERATOR, "workshop_1");
        technicianId = addUser("technician1", "维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "备件员", Role.STOREKEEPER, null);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        seedAuditEntries();
    }

    @Test
    void auditLogsRequireSupervisorAndReturnDescendingPagedContractShape() throws Exception {
        assertError(get("/api/audit-logs", null), 401, "AUTH_INVALID_CREDENTIALS");
        assertError(get("/api/audit-logs", operatorToken), 403, "FORBIDDEN");
        assertError(get("/api/audit-logs", technicianToken), 403, "FORBIDDEN");
        assertError(get("/api/audit-logs", storekeeperToken), 403, "FORBIDDEN");
        assertError(get("/api/audit-logs?object_id=abc", operatorToken), 403, "FORBIDDEN");
        HttpResponse<String> response = get("/api/audit-logs", supervisorToken);
        assertThat(response.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", response.body());
        Map<String, Object> body = json(response);
        assertThat(body.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertFields(body, "page", 1, "size", 20);
        assertThat(longValue(body, "total")).isEqualTo(7L);
        assertThat(ids(body)).containsExactly(7L, 3L, 2L, 6L, 1L, 5L, 4L);
        for (Map<String, Object> item : mapList(body.get("items"))) {
            assertThat(item.keySet()).isEqualTo(AUDIT_LOG_FIELDS);
            assertThat(item).containsKeys("before", "after", "actor_id", "actor_role", "object_id",
                    "trace_id", "ip");
        }
        Map<String, Object> first = itemById(body, 7L);
        assertNullFields(first, "actor_id", "actor_role", "before", "after", "trace_id", "ip");
        assertFields(first, "object_id", 5, "created_at", A5.toString());
        Map<String, Object> entry1 = itemById(body, 1L);
        assertFields(entry1, "actor_id", (int) supervisorId, "actor_role", "supervisor",
                "action", "work_order.dispatched", "object_type", "work_order", "object_id", 10);
        assertFields(entry1, "trace_id", "trace-1", "ip", "10.0.0.1", "created_at", A2.toString());
    }

    @Test
    void auditLogsFilterByFieldsAndTimeRangeWithStablePagination() throws Exception {
        assertThat(auditIds("?object_type=work_order")).containsExactly(3L, 2L, 1L, 5L);
        assertThat(auditIds("?object_id=10")).containsExactly(2L, 1L, 5L);
        assertThat(auditIds("?actor_id=" + technicianId)).containsExactly(2L);
        assertThat(auditIds("?actor_id=" + supervisorId)).containsExactly(3L, 1L, 5L);
        assertThat(auditIds("?action=work_order.dispatched")).containsExactly(1L, 5L);
        assertThat(auditIds("?object_type=work_order&actor_id=" + supervisorId))
                .containsExactly(3L, 1L, 5L);
        assertThat(auditIds("?object_type=user")).containsExactly(7L, 4L);
        HttpResponse<String> fromInclusive = get(
                "/api/audit-logs?from=2026-12-17T01:05:00Z", supervisorToken);
        assertThat(fromInclusive.statusCode()).isEqualTo(200);
        assertThat(ids(json(fromInclusive))).containsExactly(7L, 3L, 2L, 6L, 1L, 5L);
        assertThat(auditIds("?to=2026-12-17T01:05:00Z")).containsExactly(4L);
        assertThat(auditIds("?from=2026-12-17T01:05:00Z&to=2026-12-17T01:20:00Z"))
                .containsExactly(6L, 1L, 5L);
        HttpResponse<String> equalRange = get(
                "/api/audit-logs?from=2026-12-17T01:20:00Z&to=2026-12-17T01:20:00Z", supervisorToken);
        assertThat(equalRange.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", equalRange.body());
        assertThat(ids(json(equalRange))).isEmpty();
        assertThat(longValue(json(equalRange), "total")).isZero();
        HttpResponse<String> offsetFrom = get(
                "/api/audit-logs?from=2026-12-17T09:10:00%2B08:00", supervisorToken);
        assertThat(offsetFrom.statusCode()).isEqualTo(200);
        assertThat(ids(json(offsetFrom))).containsExactly(7L, 3L, 2L, 6L, 1L);
        assertThat(auditIds("?to=2026-12-17T09:05:00%2B08:00")).containsExactly(4L);
        assertThat(auditTotal("?from=2026-12-17T09:10:00%2B08:00")).isEqualTo(5L);
        HttpResponse<String> pageTwo = get("/api/audit-logs?page=2&size=2", supervisorToken);
        assertThat(pageTwo.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", pageTwo.body());
        Map<String, Object> pageTwoBody = json(pageTwo);
        assertThat(ids(pageTwoBody)).containsExactly(2L, 6L);
        assertFields(pageTwoBody, "page", 2, "size", 2);
        assertThat(longValue(pageTwoBody, "total")).isEqualTo(7L);
        assertThat(auditIds("?page=4&size=2")).containsExactly(4L);
        HttpResponse<String> beyond = get("/api/audit-logs?page=5&size=2", supervisorToken);
        assertThat(beyond.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", beyond.body());
        assertThat(ids(json(beyond))).isEmpty();
        assertThat(longValue(json(beyond), "total")).isEqualTo(7L);
        List<String> invalidQueries = List.of(
                "object_id=abc",
                "object_id=1.5",
                "object_id=",
                "actor_id=abc",
                "actor_id=",
                "object_type=",
                "action=",
                "from=not-a-date",
                "from=2026-12-17T01:00:00",
                "from=",
                "to=bad",
                "to=",
                "from=2026-12-17T02:00:00Z&to=2026-12-17T01:00:00Z",
                "page=0",
                "page=-1",
                "page=abc",
                "page=",
                "page=1.5",
                "size=0",
                "size=101",
                "size=abc",
                "size=",
                "page=1&page=2",
                "from=2026-12-17T01:00:00Z&from=2026-12-17T01:05:00Z",
                "foo=bar");
        for (String query : invalidQueries) {
            assertError(get("/api/audit-logs?" + query, supervisorToken), 400, "VALIDATION_ERROR");
        }
    }

    @Test
    void auditLogsDesensitizeSensitiveFieldsAndPreserveNormalValues() throws Exception {
        HttpResponse<String> response = get("/api/audit-logs?page=1&size=20", supervisorToken);
        assertThat(response.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", response.body());
        String rawBody = response.body();
        assertThat(rawBody).doesNotContain(
                "hash-secret-123", "token-secret-456", "owner-secret-789", "jwt-secret-000",
                "internal-secret", "Bearer abc.def.ghi", "abc.def.ghi", "full prompt text",
                "attachment-secret-bytes", "eyJhbGciOiJIUzI1NiJ9", "signaturevalue");
        assertThat(rawBody).contains("[REDACTED]");
        Map<String, Object> body = json(response);
        Map<String, Object> entry2 = itemById(body, 2L);
        assertFields(map(entry2.get("before")),
                "status", "assigned", "password_hash", "[REDACTED]");
        Map<String, Object> after2 = map(entry2.get("after"));
        assertFields(after2, "status", "accepted", "token", "[REDACTED]");
        assertFields(map(after2.get("nested")), "owner_token", "[REDACTED]", "ok", "keep");
        List<Map<String, Object>> itemsList = mapList(after2.get("list"));
        assertFields(itemsList.get(0), "jwt_secret", "[REDACTED]");
        assertFields(itemsList.get(1), "value", "keep-list");
        Map<String, Object> entry3 = itemById(body, 3L);
        assertThat(entry3.get("before")).isNull();
        assertFields(map(entry3.get("after")), "status", "completed",
                "x-internal-token", "[REDACTED]", "Authorization", "[REDACTED]", "prompt", "[REDACTED]");
        Map<String, Object> entry4 = itemById(body, 4L);
        assertThat(entry4.get("before")).isNull();
        assertFields(map(entry4.get("after")), "username", "ghost", "reason", "bad_credentials",
                "content", "[REDACTED]", "note", "[REDACTED]");
        Map<String, Object> entry5 = itemById(body, 5L);
        assertFields(map(entry5.get("after")), "description", "正常文本", "status", "assigned");
    }

    private void seedAuditEntries() {
        auditRecorder.record(new AuditEntry(
                supervisorId, "supervisor", "work_order.dispatched", "work_order", 10L,
                Map.of("status", "pending_dispatch"), Map.of("status", "assigned"),
                "trace-1", "10.0.0.1", A2));
        Map<String, Object> nested = Map.of("owner_token", "owner-secret-789", "ok", "keep");
        Map<String, Object> after2 = Map.of(
                "status", "accepted",
                "token", "token-secret-456",
                "nested", nested,
                "list", List.of(
                        Map.of("jwt_secret", "jwt-secret-000"),
                        Map.of("value", "keep-list")));
        auditRecorder.record(new AuditEntry(
                technicianId, "technician", "work_order.accepted", "work_order", 10L,
                Map.of("status", "assigned", "password_hash", "hash-secret-123"),
                after2, "trace-2", null, A4));
        auditRecorder.record(new AuditEntry(
                supervisorId, "supervisor", "work_order.closed", "work_order", 20L,
                null, Map.of(
                        "status", "completed",
                        "x-internal-token", "internal-secret",
                        "Authorization", "Bearer abc.def.ghi",
                        "prompt", "full prompt text"),
                null, "10.0.0.2", A4));
        auditRecorder.record(new AuditEntry(
                null, null, "auth.login_failed", "user", null,
                null, Map.of(
                        "username", "ghost",
                        "reason", "bad_credentials",
                        "content", "attachment-secret-bytes",
                        "note", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signaturevalue"),
                "trace-4", "10.0.0.3", A0));
        auditRecorder.record(new AuditEntry(
                supervisorId, "supervisor", "work_order.dispatched", "work_order", 10L,
                Map.of("status", "pending_dispatch"),
                Map.of("status", "assigned", "description", "正常文本"),
                "trace-5", "10.0.0.1", A1));
        auditRecorder.record(new AuditEntry(
                storekeeperId, "storekeeper", "spare_part.reserved", "spare_part", 5L,
                Map.of("on_hand_quantity", "10.00"), Map.of("on_hand_quantity", "8.00"),
                "trace-6", "10.0.0.4", A3));
        auditRecorder.record(new AuditEntry(
                null, null, "auth.logout", "user", 5L,
                null, null, null, null, A5));
    }

    private List<Long> auditIds(String query) throws Exception {
        return ids(json(get("/api/audit-logs" + query, supervisorToken)));
    }

    private long auditTotal(String query) throws Exception {
        return longValue(json(get("/api/audit-logs" + query, supervisorToken)), "total");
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

    private List<Long> ids(Map<String, Object> pageBody) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> item : mapList(pageBody.get("items"))) {
            ids.add(longValue(item, "id"));
        }
        return ids;
    }

    private Map<String, Object> itemById(Map<String, Object> pageBody, long id) {
        return mapList(pageBody.get("items")).stream()
                .filter(item -> longValue(item, "id") == id)
                .findFirst()
                .orElseThrow();
    }

    private static void assertFields(Map<String, Object> map, Object... keyValues) {
        for (int index = 0; index < keyValues.length; index += 2) {
            assertThat(map.get((String) keyValues[index])).isEqualTo(keyValues[index + 1]);
        }
    }

    private static void assertNullFields(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            assertThat(map.get(key)).as(key).isNull();
        }
    }
}
