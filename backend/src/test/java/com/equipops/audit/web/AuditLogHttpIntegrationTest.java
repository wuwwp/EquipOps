package com.equipops.audit.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.QueryIntegrationTestConfig;
import com.equipops.testsupport.RecordingAuditRecorder;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-audit-query-jwt-secret-at-least-32-bytes"
        })
@Import(QueryIntegrationTestConfig.class)
class AuditLogHttpIntegrationTest {

    private static final Instant A0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant A1 = Instant.parse("2026-12-17T01:05:00Z");
    private static final Instant A2 = Instant.parse("2026-12-17T01:10:00Z");
    private static final Instant A3 = Instant.parse("2026-12-17T01:15:00Z");
    private static final Instant A4 = Instant.parse("2026-12-17T01:20:00Z");
    private static final Instant A5 = Instant.parse("2026-12-17T01:25:00Z");
    private static final Set<String> AUDIT_LOG_FIELDS = Set.of(
            "id", "actor_id", "actor_role", "action", "object_type", "object_id", "before", "after",
            "trace_id", "ip", "created_at");

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Autowired
    private MutableClock clock;

    @Autowired
    private InMemoryUserRepository userRepository;

    @Autowired
    private RecordingAuditRecorder auditRecorder;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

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
        operatorId = userRepository.addUser(
                "operator1", "操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        technicianId = userRepository.addUser(
                "technician1", "维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        supervisorId = userRepository.addUser(
                "supervisor1", "维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        storekeeperId = userRepository.addUser(
                "storekeeper1", "备件员", "DemoPass123", Role.STOREKEEPER, null, true);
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
        assertThat(body.get("page")).isEqualTo(1);
        assertThat(body.get("size")).isEqualTo(20);
        assertThat(((Number) body.get("total")).longValue()).isEqualTo(7L);
        assertThat(ids(body)).containsExactly(7L, 3L, 2L, 6L, 1L, 5L, 4L);
        for (Map<String, Object> item : items(body)) {
            assertThat(item.keySet()).isEqualTo(AUDIT_LOG_FIELDS);
            assertThat(item).containsKeys("before", "after", "actor_id", "actor_role", "object_id",
                    "trace_id", "ip");
        }
        Map<String, Object> first = itemById(body, 7L);
        assertThat(first.get("actor_id")).isNull();
        assertThat(first.get("actor_role")).isNull();
        assertThat(first.get("object_id")).isEqualTo(5);
        assertThat(first.get("before")).isNull();
        assertThat(first.get("after")).isNull();
        assertThat(first.get("trace_id")).isNull();
        assertThat(first.get("ip")).isNull();
        assertThat(first.get("created_at")).isEqualTo(A5.toString());
        Map<String, Object> entry1 = itemById(body, 1L);
        assertThat(entry1.get("actor_id")).isEqualTo((int) supervisorId);
        assertThat(entry1.get("actor_role")).isEqualTo("supervisor");
        assertThat(entry1.get("action")).isEqualTo("work_order.dispatched");
        assertThat(entry1.get("object_type")).isEqualTo("work_order");
        assertThat(entry1.get("object_id")).isEqualTo(10);
        assertThat(entry1.get("trace_id")).isEqualTo("trace-1");
        assertThat(entry1.get("ip")).isEqualTo("10.0.0.1");
        assertThat(entry1.get("created_at")).isEqualTo(A2.toString());
    }

    @Test
    void auditLogsFilterByFieldsAndTimeRangeWithStablePagination() throws Exception {
        assertThat(ids(json(get("/api/audit-logs?object_type=work_order", supervisorToken))))
                .containsExactly(3L, 2L, 1L, 5L);
        assertThat(ids(json(get("/api/audit-logs?object_id=10", supervisorToken))))
                .containsExactly(2L, 1L, 5L);
        assertThat(ids(json(get("/api/audit-logs?actor_id=" + technicianId, supervisorToken))))
                .containsExactly(2L);
        assertThat(ids(json(get("/api/audit-logs?actor_id=" + supervisorId, supervisorToken))))
                .containsExactly(3L, 1L, 5L);
        assertThat(ids(json(get("/api/audit-logs?action=work_order.dispatched", supervisorToken))))
                .containsExactly(1L, 5L);
        assertThat(ids(json(get(
                "/api/audit-logs?object_type=work_order&actor_id=" + supervisorId, supervisorToken))))
                .containsExactly(3L, 1L, 5L);
        assertThat(ids(json(get("/api/audit-logs?object_type=user", supervisorToken))))
                .containsExactly(7L, 4L);

        HttpResponse<String> fromInclusive = get(
                "/api/audit-logs?from=2026-12-17T01:05:00Z", supervisorToken);
        assertThat(fromInclusive.statusCode()).isEqualTo(200);
        assertThat(ids(json(fromInclusive))).containsExactly(7L, 3L, 2L, 6L, 1L, 5L);
        assertThat(ids(json(get("/api/audit-logs?to=2026-12-17T01:05:00Z", supervisorToken))))
                .containsExactly(4L);
        assertThat(ids(json(get(
                "/api/audit-logs?from=2026-12-17T01:05:00Z&to=2026-12-17T01:20:00Z", supervisorToken))))
                .containsExactly(6L, 1L, 5L);
        HttpResponse<String> equalRange = get(
                "/api/audit-logs?from=2026-12-17T01:20:00Z&to=2026-12-17T01:20:00Z", supervisorToken);
        assertThat(equalRange.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", equalRange.body());
        assertThat(ids(json(equalRange))).isEmpty();
        assertThat(((Number) json(equalRange).get("total")).longValue()).isZero();

        HttpResponse<String> offsetFrom = get(
                "/api/audit-logs?from=2026-12-17T09:10:00%2B08:00", supervisorToken);
        assertThat(offsetFrom.statusCode()).isEqualTo(200);
        assertThat(ids(json(offsetFrom))).containsExactly(7L, 3L, 2L, 6L, 1L);
        assertThat(ids(json(get("/api/audit-logs?to=2026-12-17T09:05:00%2B08:00", supervisorToken))))
                .containsExactly(4L);
        assertThat(
                ((Number) json(get("/api/audit-logs?from=2026-12-17T09:10:00%2B08:00", supervisorToken))
                        .get("total")).longValue())
                .isEqualTo(5L);

        HttpResponse<String> pageTwo = get("/api/audit-logs?page=2&size=2", supervisorToken);
        assertThat(pageTwo.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", pageTwo.body());
        assertThat(ids(json(pageTwo))).containsExactly(2L, 6L);
        assertThat(json(pageTwo).get("page")).isEqualTo(2);
        assertThat(json(pageTwo).get("size")).isEqualTo(2);
        assertThat(((Number) json(pageTwo).get("total")).longValue()).isEqualTo(7L);
        assertThat(ids(json(get("/api/audit-logs?page=4&size=2", supervisorToken))))
                .containsExactly(4L);
        HttpResponse<String> beyond = get("/api/audit-logs?page=5&size=2", supervisorToken);
        assertThat(beyond.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AuditLogListResponse", beyond.body());
        assertThat(ids(json(beyond))).isEmpty();
        assertThat(((Number) json(beyond).get("total")).longValue()).isEqualTo(7L);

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
        Map<String, Object> before2 = map(entry2.get("before"));
        assertThat(before2.get("status")).isEqualTo("assigned");
        assertThat(before2.get("password_hash")).isEqualTo("[REDACTED]");
        Map<String, Object> after2 = map(entry2.get("after"));
        assertThat(after2.get("status")).isEqualTo("accepted");
        assertThat(after2.get("token")).isEqualTo("[REDACTED]");
        Map<String, Object> nested = map(after2.get("nested"));
        assertThat(nested.get("owner_token")).isEqualTo("[REDACTED]");
        assertThat(nested.get("ok")).isEqualTo("keep");
        List<Map<String, Object>> itemsList = list(after2.get("list"));
        assertThat(itemsList.get(0).get("jwt_secret")).isEqualTo("[REDACTED]");
        assertThat(itemsList.get(1).get("value")).isEqualTo("keep-list");

        Map<String, Object> entry3 = itemById(body, 3L);
        assertThat(entry3.get("before")).isNull();
        Map<String, Object> after3 = map(entry3.get("after"));
        assertThat(after3.get("status")).isEqualTo("completed");
        assertThat(after3.get("x-internal-token")).isEqualTo("[REDACTED]");
        assertThat(after3.get("Authorization")).isEqualTo("[REDACTED]");
        assertThat(after3.get("prompt")).isEqualTo("[REDACTED]");

        Map<String, Object> entry4 = itemById(body, 4L);
        assertThat(entry4.get("before")).isNull();
        Map<String, Object> after4 = map(entry4.get("after"));
        assertThat(after4.get("username")).isEqualTo("ghost");
        assertThat(after4.get("reason")).isEqualTo("bad_credentials");
        assertThat(after4.get("content")).isEqualTo("[REDACTED]");
        assertThat(after4.get("note")).isEqualTo("[REDACTED]");

        Map<String, Object> entry5 = itemById(body, 5L);
        Map<String, Object> after5 = map(entry5.get("after"));
        assertThat(after5.get("description")).isEqualTo("正常文本");
        assertThat(after5.get("status")).isEqualTo("assigned");
    }

    private void seedAuditEntries() {
        auditRecorder.record(new AuditEntry(
                supervisorId, "supervisor", "work_order.dispatched", "work_order", 10L,
                mapOf("status", "pending_dispatch"),
                mapOf("status", "assigned"),
                "trace-1", "10.0.0.1", A2));

        Map<String, Object> before2 = new LinkedHashMap<>();
        before2.put("status", "assigned");
        before2.put("password_hash", "hash-secret-123");
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("owner_token", "owner-secret-789");
        nested.put("ok", "keep");
        Map<String, Object> after2 = new LinkedHashMap<>();
        after2.put("status", "accepted");
        after2.put("token", "token-secret-456");
        after2.put("nested", nested);
        after2.put("list", List.of(
                mapOf("jwt_secret", "jwt-secret-000"),
                mapOf("value", "keep-list")));
        auditRecorder.record(new AuditEntry(
                technicianId, "technician", "work_order.accepted", "work_order", 10L,
                before2, after2, "trace-2", null, A4));

        Map<String, Object> after3 = new LinkedHashMap<>();
        after3.put("status", "completed");
        after3.put("x-internal-token", "internal-secret");
        after3.put("Authorization", "Bearer abc.def.ghi");
        after3.put("prompt", "full prompt text");
        auditRecorder.record(new AuditEntry(
                supervisorId, "supervisor", "work_order.closed", "work_order", 20L,
                null, after3, null, "10.0.0.2", A4));

        Map<String, Object> after4 = new LinkedHashMap<>();
        after4.put("username", "ghost");
        after4.put("reason", "bad_credentials");
        after4.put("content", "attachment-secret-bytes");
        after4.put("note", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signaturevalue");
        auditRecorder.record(new AuditEntry(
                null, null, "auth.login_failed", "user", null,
                null, after4, "trace-4", "10.0.0.3", A0));

        Map<String, Object> after5 = new LinkedHashMap<>();
        after5.put("status", "assigned");
        after5.put("description", "正常文本");
        auditRecorder.record(new AuditEntry(
                supervisorId, "supervisor", "work_order.dispatched", "work_order", 10L,
                mapOf("status", "pending_dispatch"), after5, "trace-5", "10.0.0.1", A1));

        auditRecorder.record(new AuditEntry(
                storekeeperId, "storekeeper", "spare_part.reserved", "spare_part", 5L,
                mapOf("on_hand_quantity", "10.00"),
                mapOf("on_hand_quantity", "8.00"),
                "trace-6", "10.0.0.4", A3));

        auditRecorder.record(new AuditEntry(
                null, null, "auth.logout", "user", 5L,
                null, null, null, null, A5));
    }

    private static Map<String, Object> mapOf(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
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

    private Map<String, Object> itemById(Map<String, Object> pageBody, long id) {
        return items(pageBody).stream()
                .filter(item -> ((Number) item.get("id")).longValue() == id)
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
}
