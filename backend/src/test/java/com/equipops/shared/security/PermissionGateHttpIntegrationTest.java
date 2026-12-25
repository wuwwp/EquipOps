package com.equipops.shared.security;

import static com.equipops.shared.contract.AuthorizationMatrixFixture.EXPECTED_OPERATIONS;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.agent.AgentAdviceService;
import com.equipops.audit.AuditLogQueryService;
import com.equipops.catalog.CatalogService;
import com.equipops.identity.AuthService;
import com.equipops.identity.UserRepository;
import com.equipops.intake.AlarmEpisodeService;
import com.equipops.intake.IntakeService;
import com.equipops.intake.SourceEventService;
import com.equipops.inventory.InventoryService;
import com.equipops.permit.SafetyPermitService;
import com.equipops.repair.WorkOrderAcceptanceService;
import com.equipops.repair.WorkOrderCancelService;
import com.equipops.repair.WorkOrderProgressService;
import com.equipops.shared.contract.AuthorizationMatrixFixture.ExpectedOperation;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.telemetry.TelemetryQueryService;
import com.equipops.testsupport.HttpTestSupport;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.WorkOrderActionService;
import com.equipops.workorder.query.WorkOrderQueryService;

/**
 * P2 HTTP gate matrix over the real JWT filter chain and method security.
 * Denied cells must be 403 before Controller entry; allowed cells must pass
 * HTTP authentication, JWT authority mapping and method security (status is
 * deliberately not required to be 2xx because Controller dependencies are
 * mocked here; each endpoint's success semantics is covered by its own HTTP
 * integration test suite).
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-permission-gate-jwt-secret-at-least-32-bytes"
        })
@Import(PermissionGateHttpIntegrationTest.TestConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PermissionGateHttpIntegrationTest extends HttpTestSupport {

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner() {
            return new TestTransactionRunner();
        }
    }

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private AuditLogQueryService auditLogQueryService;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private AgentAdviceService agentAdviceService;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private CatalogService catalogService;

    @MockitoBean
    private SafetyPermitService safetyPermitService;

    @MockitoBean
    private IdempotentCommandExecutor idempotentCommandExecutor;

    @MockitoBean
    private WorkOrderActionService workOrderActionService;

    @MockitoBean
    private InventoryService inventoryService;

    @MockitoBean
    private WorkOrderQueryService workOrderQueryService;

    @MockitoBean
    private AlarmEpisodeService alarmEpisodeService;

    @MockitoBean
    private IntakeService intakeService;

    @MockitoBean
    private SourceEventService sourceEventService;

    @MockitoBean
    private WorkOrderProgressService workOrderProgressService;

    @MockitoBean
    private WorkOrderCancelService workOrderCancelService;

    @MockitoBean
    private WorkOrderAcceptanceService workOrderAcceptanceService;

    @MockitoBean
    private TelemetryQueryService telemetryQueryService;

    private final Map<Role, String> tokens = new HashMap<>();

    @BeforeAll
    void mintRoleTokens() {
        for (Role role : Role.values()) {
            long userId = 100L + role.ordinal();
            tokens.put(role, token(userId, "matrix_" + role.code(), role, null));
        }
    }

    static Stream<Arguments> jwtOperations() {
        return EXPECTED_OPERATIONS.stream().map(Arguments::of);
    }

    static Stream<Arguments> roleMatrixCells() {
        return EXPECTED_OPERATIONS.stream().flatMap(operation -> Stream.of(Role.values())
                .map(role -> Arguments.of(operation, role)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("jwtOperations")
    void missingJwtReturns401ForEveryJwtOperation(ExpectedOperation operation) throws Exception {
        HttpResponse<String> response = send(operation, null);

        assertError(response, 401, "AUTH_INVALID_CREDENTIALS", operation.key());
    }

    @ParameterizedTest(name = "{0} as {1}")
    @MethodSource("roleMatrixCells")
    void rolePermissionMatrixHasExactly81AllowedAnd79DeniedCells(
            ExpectedOperation operation, Role role) throws Exception {
        HttpResponse<String> response = send(operation, role);
        String scenario = operation.key() + " as " + role.code();

        if (operation.allows(role)) {
            assertThat(response.statusCode())
                    .as("%s must pass HTTP authentication, routing and method security", scenario)
                    .isNotIn(401, 403, 404);
        } else {
            assertError(response, 403, "FORBIDDEN", scenario);
        }
    }

    private HttpResponse<String> send(ExpectedOperation operation, Role role) throws Exception {
        String path = requestPath(operation);
        boolean write = !"GET".equals(operation.method());
        boolean bodyAllowed = write && !NO_BODY_PATHS.contains(operation.path());
        Map<String, String> headers = new HashMap<>();
        if (role != null) {
            headers.put("Authorization", "Bearer " + tokens.get(role));
        }
        if (write) {
            headers.put("Idempotency-Key", "matrix-" + UUID.randomUUID());
        }
        return sendRaw(
                operation.method(),
                path,
                bodyAllowed ? "{}" : null,
                bodyAllowed ? "application/json" : null,
                null,
                headers);
    }

    private static final Set<String> NO_BODY_PATHS = Set.of(
            "/api/work-orders/{id}/accept",
            "/api/work-orders/{id}/submit-acceptance",
            "/api/work-orders/{id}/close",
            "/api/reservations/{id}/release");

    private static String requestPath(ExpectedOperation operation) {
        String path = operation.path()
                .replace("{token}", "matrix-token")
                .replace("{id}", "1")
                .replace("{event_row_id}", "1");
        if ("/api/users".equals(path)) {
            return path + "?role=technician";
        }
        return path;
    }
}