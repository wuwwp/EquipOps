package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;

import com.equipops.shared.web.ApiException;
import com.equipops.testsupport.HttpTestSupport;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.NoOpTransactionManager;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.query.WorkOrderQueryService;

/**
 * P5 denial observability over the real HTTP security chain and MVC exception
 * boundary: permission and out-of-scope denials emit one sanitized
 * {@code authz_denied} line; 401, ordinary 404 and state conflicts do not.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-authz-denial-jwt-secret-at-least-32-bytes"
        })
@Import(AuthzDenialHttpIntegrationTest.TestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class AuthzDenialHttpIntegrationTest extends HttpTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    @Autowired
    private InMemoryUserRepository users;

    @Autowired
    private MutableClock clock;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private WorkOrderQueryService workOrderQueryService;

    @BeforeEach
    void reset() {
        users.clear();
        clock.setInstant(T0);
    }

    @Test
    void permissionDeniedEmitsOneSanitizedLogWithPermissionAndRouteTemplate(CapturedOutput output)
            throws Exception {
        long technicianId = users.addUser("audit_user", "维修工", "DemoPass123",
                Role.TECHNICIAN, "workshop_1", true);
        String sensitiveUsername = "secret_username_marker";
        String token = token(technicianId, sensitiveUsername, Role.TECHNICIAN, "workshop_1");
        String traceId = "trace-perm-denied-0001";
        String queryMarker = "query_marker_abc";

        HttpResponse<String> response = get(
                "/api/audit-logs?secret=" + queryMarker,
                token,
                Map.of("X-Trace-Id", traceId));

        assertError(response, 403, "FORBIDDEN");
        assertThat(response.body())
                .doesNotContain("PERMISSION_DENIED")
                .doesNotContain("denial_reason")
                .doesNotContain("reason");
        String eventLine = singleDenialLine(output, traceId);
        assertThat(eventLine)
                .contains("event=authz_denied")
                .contains("trace_id=" + traceId)
                .contains("actor_id=" + technicianId)
                .contains("role=technician")
                .contains("permission=audit_log:read")
                .contains("route_template=/api/audit-logs")
                .contains("reason=PERMISSION_DENIED")
                .contains("http_status=403");
        assertThat(eventLine)
                .doesNotContain(token)
                .doesNotContain(sensitiveUsername)
                .doesNotContain("audit_user")
                .doesNotContain(queryMarker)
                .doesNotContain("DemoPass123");
    }

    @Test
    void outOfScopeUsesSame404EnvelopeAndLogsReasonWithoutRawResourceId(CapturedOutput output)
            throws Exception {
        long operatorId = users.addUser("scope_user", "操作工", "DemoPass123",
                Role.OPERATOR, "workshop_1", true);
        String token = token(operatorId, "scope_user", Role.OPERATOR, "workshop_1");
        when(workOrderQueryService.detail(eq(98765L), any()))
                .thenThrow(ApiException.outOfScope("工单不存在"));
        String traceId = "trace-out-of-scope-0001";

        HttpResponse<String> response = get(
                "/api/work-orders/98765", token, Map.of("X-Trace-Id", traceId));

        Map<String, Object> body = assertError(response, 404, "NOT_FOUND");
        assertThat(body.keySet()).containsExactlyInAnyOrder("code", "message", "details", "trace_id");
        assertThat(body.get("message")).isEqualTo("工单不存在");
        assertThat(map(body.get("details"))).isEmpty();
        assertThat(response.body())
                .doesNotContain("OUT_OF_SCOPE")
                .doesNotContain("denial_reason")
                .doesNotContain("reason");

        String eventLine = singleDenialLine(output, traceId);
        assertThat(eventLine)
                .contains("event=authz_denied")
                .contains("trace_id=" + traceId)
                .contains("actor_id=" + operatorId)
                .contains("role=operator")
                .contains("permission=work_order:read")
                .contains("route_template=/api/work-orders/{id}")
                .contains("reason=OUT_OF_SCOPE")
                .contains("http_status=404");
        assertThat(eventLine)
                .doesNotContain("98765")
                .doesNotContain("scope_user")
                .doesNotContain(token);
    }

    @Test
    void ordinaryNotFoundIsNotLoggedAsAuthzDenial(CapturedOutput output) throws Exception {
        long operatorId = users.addUser("missing_user", "操作工", "DemoPass123",
                Role.OPERATOR, "workshop_1", true);
        String token = token(operatorId, "missing_user", Role.OPERATOR, "workshop_1");
        when(workOrderQueryService.detail(eq(555L), any()))
                .thenThrow(ApiException.notFound("工单不存在"));
        String traceId = "trace-plain-not-found-0001";

        HttpResponse<String> response = get(
                "/api/work-orders/555", token, Map.of("X-Trace-Id", traceId));

        assertError(response, 404, "NOT_FOUND");
        assertThat(denialLines(output, traceId)).isEmpty();
    }

    @Test
    void stateConflictIsNotLoggedAsAuthzDenial(CapturedOutput output) throws Exception {
        long operatorId = users.addUser("conflict_user", "操作工", "DemoPass123",
                Role.OPERATOR, "workshop_1", true);
        String token = token(operatorId, "conflict_user", Role.OPERATOR, "workshop_1");
        when(workOrderQueryService.detail(eq(777L), any()))
                .thenThrow(new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                        "状态不允许", Map.of(), null));
        String traceId = "trace-state-conflict-0001";

        HttpResponse<String> response = get(
                "/api/work-orders/777", token, Map.of("X-Trace-Id", traceId));

        assertError(response, 409, "INVALID_TRANSITION");
        assertThat(denialLines(output, traceId)).isEmpty();
    }

    @Test
    void unauthenticated401IsNotLoggedAsAuthzDenial(CapturedOutput output) throws Exception {
        String traceId = "trace-unauth-0001";

        HttpResponse<String> response = get(
                "/api/auth/me", null, Map.of("X-Trace-Id", traceId));

        assertError(response, 401, "AUTH_INVALID_CREDENTIALS");
        assertThat(denialLines(output, traceId)).isEmpty();
    }

    private static String singleDenialLine(CapturedOutput output, String traceId) {
        var lines = denialLines(output, traceId);
        assertThat(lines)
                .as("exactly one authz_denied line for trace %s", traceId)
                .hasSize(1);
        return lines.getFirst();
    }

    private static java.util.List<String> denialLines(CapturedOutput output, String traceId) {
        return Arrays.stream(output.getOut().split("\\R"))
                .filter(line -> line.contains("event=authz_denied"))
                .filter(line -> line.contains("trace_id=" + traceId))
                .toList();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }

        @Bean
        @Primary
        InMemoryUserRepository inMemoryUserRepository() {
            return new InMemoryUserRepository();
        }

        @Bean
        @Primary
        RecordingAuditRecorder recordingAuditRecorder() {
            return new RecordingAuditRecorder();
        }

        @Bean
        PlatformTransactionManager platformTransactionManager() {
            return new NoOpTransactionManager();
        }

        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner() {
            return new TestTransactionRunner();
        }
    }
}