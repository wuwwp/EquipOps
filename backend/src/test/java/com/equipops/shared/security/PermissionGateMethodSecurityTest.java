package com.equipops.shared.security;

import static com.equipops.shared.contract.AuthorizationMatrixFixture.EXPECTED_OPERATIONS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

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
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.WorkOrderActionService;
import com.equipops.workorder.query.WorkOrderQueryService;

/**
 * Calls every real Spring-proxied JWT Handler with a valid identity that has
 * every permission of an allowed role except the target one. Method security
 * must deny before any Controller dependency or business collaboration runs.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-jwt-secret-at-least-32-bytes-long"
        })
@Import(PermissionGateMethodSecurityTest.TestConfig.class)
class PermissionGateMethodSecurityTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner() {
            return new TestTransactionRunner();
        }
    }

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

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

    @BeforeEach
    void clearMockInvocations() {
        clearInvocations(allMocks());
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    static Stream<Arguments> missingPermissionScenarios() {
        return EXPECTED_OPERATIONS.stream().map(Arguments::of);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("missingPermissionScenarios")
    void handlerDeniesBeforeDependenciesWhenOnlyTargetPermissionIsMissing(ExpectedOperation expected)
            throws Exception {
        Permission targetPermission = Permission.fromCode(expected.permission()).orElseThrow();
        Role allowedRole = expected.firstAllowedRole();
        assertThat(RolePermissions.grants(allowedRole, targetPermission))
                .as("%s should be an allowed role for %s", allowedRole, expected.key())
                .isTrue();

        List<GrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority(allowedRole.authority()));
        RolePermissions.permissions(allowedRole).stream()
                .filter(permission -> permission != targetPermission)
                .forEach(permission -> authorities.add(new SimpleGrantedAuthority(permission.code())));
        Authentication principal = UsernamePasswordAuthenticationToken.authenticated(
                "42", "test-identity", authorities);
        SecurityContextHolder.getContext().setAuthentication(principal);

        HandlerMethod handler = apiHandlerMethods().get(expected.key());
        assertThat(handler).as("handler for %s", expected.key()).isNotNull();
        Object controller = applicationContext.getBean(handler.getBeanType());
        Object[] arguments = Arrays.stream(handler.getMethod().getParameterTypes())
                .map(PermissionGateMethodSecurityTest::dummyArgument)
                .toArray();

        Throwable thrown = catchThrowable(() -> handler.getMethod().invoke(controller, arguments));

        assertThat(thrown).as("method security denial for %s", expected.key()).isNotNull();
        Throwable cause = unwrap(thrown);
        assertThat(cause)
                .as("method security must deny %s with %s", expected.key(), targetPermission.code())
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(allMocks());
    }

    private Object[] allMocks() {
        return new Object[] {
                jdbcTemplate,
                auditLogQueryService,
                authService,
                agentAdviceService,
                userRepository,
                catalogService,
                safetyPermitService,
                idempotentCommandExecutor,
                workOrderActionService,
                inventoryService,
                workOrderQueryService,
                alarmEpisodeService,
                intakeService,
                sourceEventService,
                workOrderProgressService,
                workOrderCancelService,
                workOrderAcceptanceService,
                telemetryQueryService
        };
    }

    private static Throwable unwrap(Throwable thrown) {
        Throwable current = thrown;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static Object dummyArgument(Class<?> type) {
        if (type == long.class) {
            return 1L;
        }
        if (type == int.class) {
            return 1;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == double.class) {
            return 0.0d;
        }
        return null;
    }

    private Map<String, HandlerMethod> apiHandlerMethods() {
        Map<String, HandlerMethod> handlers = new TreeMap<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : requestMappingHandlerMapping
                .getHandlerMethods().entrySet()) {
            RequestMappingInfo info = entry.getKey();
            Set<String> patterns = info.getPathPatternsCondition() != null
                    ? info.getPathPatternsCondition().getPatternValues()
                    : info.getPatternsCondition().getPatterns();
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : patterns) {
                if (!pattern.startsWith("/api/")) {
                    continue;
                }
                for (RequestMethod method : methods) {
                    handlers.put(method.name() + " " + pattern, entry.getValue());
                }
            }
        }
        return handlers;
    }
}