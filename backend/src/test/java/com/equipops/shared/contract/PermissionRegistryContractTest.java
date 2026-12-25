package com.equipops.shared.contract;

import static com.equipops.shared.contract.AuthorizationMatrixFixture.EXPECTED_OPERATIONS;
import static com.equipops.shared.contract.AuthorizationMatrixFixture.NON_JWT_OPERATIONS;
import static com.equipops.shared.contract.AuthorizationMatrixFixture.expectedJwtKeys;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.annotation.Secured;
import org.springframework.security.access.prepost.PostAuthorize;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.equipops.shared.contract.AuthorizationMatrixFixture.ExpectedOperation;
import com.equipops.shared.security.Permission;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.RolePermissions;
import com.equipops.testsupport.TestTransactionRunner;

import org.yaml.snakeyaml.Yaml;

/**
 * Contract checks against the independently written fixture table. Production
 * permission mappings and OpenAPI annotations cannot define these expectations.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-jwt-secret-at-least-32-bytes-long"
        })
@Import(PermissionRegistryContractTest.TestConfig.class)
class PermissionRegistryContractTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner() {
            return new TestTransactionRunner();
        }
    }

    private static final Path CONTRACT_PATH = Path.of("..", "openapi", "equipops-v1.yaml");
    private static final List<String> HTTP_METHODS = List.of("get", "post", "put", "patch", "delete");
    private static final String PERMISSION_EXTENSION = "x-equipops-permission";
    private static final Pattern SINGLE_AUTHORITY =
            Pattern.compile("^hasAuthority\\('([a-z][a-z0-9_]*(?::[a-z][a-z0-9_]*)+)'\\)$");

    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @Test
    void permissionEnumMatchesExactlyTheApprovedCodesFromIndependentTable() {
        Set<String> expectedCodes = EXPECTED_OPERATIONS.stream()
                .map(ExpectedOperation::permission)
                .collect(Collectors.toCollection(TreeSet::new));
        assertThat(expectedCodes).hasSize(37);

        List<String> actualCodes = Arrays.stream(Permission.values())
                .map(Permission::code)
                .toList();
        assertThat(actualCodes)
                .doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(expectedCodes);
        assertThat(Permission.values()).hasSize(37);
    }

    @Test
    void rolePermissionsMatchIndependentOperationTableExactly() {
        Map<Role, Set<Permission>> expectedByRole = new EnumMap<>(Role.class);
        for (Role role : Role.values()) {
            expectedByRole.put(role, EnumSet.noneOf(Permission.class));
        }
        for (ExpectedOperation expected : EXPECTED_OPERATIONS) {
            Permission permission = Permission.fromCode(expected.permission())
                    .orElseThrow(() -> new AssertionError("unknown expected permission: " + expected.permission()));
            for (Role role : expected.roles()) {
                expectedByRole.get(role).add(permission);
            }
        }

        assertThat(RolePermissions.all().keySet())
                .containsExactlyInAnyOrderElementsOf(EnumSet.allOf(Role.class));
        for (Role role : Role.values()) {
            assertThat(RolePermissions.permissions(role))
                    .as("production permissions for %s", role)
                    .containsExactlyInAnyOrderElementsOf(expectedByRole.get(role));
        }

        assertThat(RolePermissions.permissions(Role.OPERATOR)).hasSize(10);
        assertThat(RolePermissions.permissions(Role.TECHNICIAN)).hasSize(20);
        assertThat(RolePermissions.permissions(Role.SUPERVISOR)).hasSize(26);
        assertThat(RolePermissions.permissions(Role.STOREKEEPER)).hasSize(13);

        Map<Role, Long> allowedOperationsByRole = new EnumMap<>(Role.class);
        for (Role role : Role.values()) {
            long allowed = EXPECTED_OPERATIONS.stream()
                    .filter(expected -> expected.roles().contains(role))
                    .count();
            allowedOperationsByRole.put(role, allowed);
        }
        assertThat(allowedOperationsByRole.get(Role.OPERATOR)).isEqualTo(13L);
        assertThat(allowedOperationsByRole.get(Role.TECHNICIAN)).isEqualTo(23L);
        assertThat(allowedOperationsByRole.get(Role.SUPERVISOR)).isEqualTo(29L);
        assertThat(allowedOperationsByRole.get(Role.STOREKEEPER)).isEqualTo(16L);

        long totalAllowed = allowedOperationsByRole.values().stream().mapToLong(Long::longValue).sum();
        long totalCells = (long) EXPECTED_OPERATIONS.size() * Role.values().length;
        assertThat(EXPECTED_OPERATIONS).hasSize(40);
        assertThat(totalCells).isEqualTo(160L);
        assertThat(totalAllowed).isEqualTo(81L);
        assertThat(totalCells - totalAllowed).isEqualTo(79L);

        for (Permission permission : Permission.values()) {
            boolean ownedBySomeRole = Arrays.stream(Role.values())
                    .anyMatch(role -> RolePermissions.grants(role, permission));
            assertThat(ownedBySomeRole)
                    .as("permission %s must be granted to at least one role", permission.code())
                    .isTrue();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void openApiDeclaresExactlyOnePermissionExtensionForEachIndependentJwtOperation() {
        Map<String, Map<String, Object>> operations = readContractOperations();
        assertThat(operations).hasSize(43);

        Set<String> expectedKeys = expectedJwtKeys();
        for (ExpectedOperation expected : EXPECTED_OPERATIONS) {
            Map<String, Object> operation = operations.get(expected.key());
            assertThat(operation).as("contract operation %s", expected.key()).isNotNull();
            assertThat(operation.get(PERMISSION_EXTENSION))
                    .as("%s permission extension", expected.key())
                    .isEqualTo(expected.permission());
        }
        for (String key : NON_JWT_OPERATIONS) {
            assertThat(operations.get(key)).as("contract operation %s", key).isNotNull();
            assertThat(operations.get(key))
                    .as("%s must not declare %s", key, PERMISSION_EXTENSION)
                    .doesNotContainKey(PERMISSION_EXTENSION);
        }

        Set<String> allExpectedKeys = new TreeSet<>(expectedKeys);
        allExpectedKeys.addAll(NON_JWT_OPERATIONS);
        assertThat(operations.keySet()).containsExactlyInAnyOrderElementsOf(allExpectedKeys);
    }

    @Test
    void everyJwtHandlerUsesExactlyOneApprovedPermissionAuthority() {
        Map<String, HandlerMethod> handlers = apiHandlerMethods();
        Set<String> allExpectedKeys = new TreeSet<>(expectedJwtKeys());
        allExpectedKeys.addAll(NON_JWT_OPERATIONS);
        assertThat(handlers.keySet()).containsExactlyInAnyOrderElementsOf(allExpectedKeys);

        for (ExpectedOperation expected : EXPECTED_OPERATIONS) {
            HandlerMethod handler = handlers.get(expected.key());
            assertThat(handler).as("handler for %s", expected.key()).isNotNull();

            PreAuthorize preAuthorize = handler.getMethodAnnotation(PreAuthorize.class);
            assertThat(preAuthorize)
                    .as("method-level @PreAuthorize on %s", expected.key())
                    .isNotNull();
            String expression = preAuthorize.value();
            assertThat(expression)
                    .as("@PreAuthorize expression for %s", expected.key())
                    .isEqualTo("hasAuthority('" + expected.permission() + "')");
            Matcher matcher = SINGLE_AUTHORITY.matcher(expression);
            assertThat(matcher.matches())
                    .as("single permission expression for %s: %s", expected.key(), expression)
                    .isTrue();
            assertThat(Permission.fromCode(matcher.group(1)))
                    .as("permission code on %s", expected.key())
                    .isPresent();

            assertThat(handler.getMethodAnnotation(PostAuthorize.class))
                    .as("no @PostAuthorize on %s", expected.key())
                    .isNull();
            assertThat(handler.getMethodAnnotation(Secured.class))
                    .as("no @Secured on %s", expected.key())
                    .isNull();
        }

        for (String key : NON_JWT_OPERATIONS) {
            HandlerMethod handler = handlers.get(key);
            assertThat(handler).as("handler for %s", key).isNotNull();
            assertThat(handler.getMethodAnnotation(PreAuthorize.class))
                    .as("%s must not use user method security", key)
                    .isNull();
            assertThat(handler.getMethodAnnotation(PostAuthorize.class))
                    .as("%s must not use @PostAuthorize", key)
                    .isNull();
            assertThat(handler.getMethodAnnotation(Secured.class))
                    .as("%s must not use @Secured", key)
                    .isNull();
        }

        Set<Class<?>> controllerTypes = handlers.values().stream()
                .map(HandlerMethod::getBeanType)
                .collect(Collectors.toSet());
        for (Class<?> controllerType : controllerTypes) {
            assertThat(AnnotatedElementUtils.findMergedAnnotation(controllerType, PreAuthorize.class))
                    .as("no class-level @PreAuthorize on %s", controllerType.getSimpleName())
                    .isNull();
            assertThat(AnnotatedElementUtils.findMergedAnnotation(controllerType, PostAuthorize.class))
                    .as("no class-level @PostAuthorize on %s", controllerType.getSimpleName())
                    .isNull();
            assertThat(AnnotatedElementUtils.findMergedAnnotation(controllerType, Secured.class))
                    .as("no class-level @Secured on %s", controllerType.getSimpleName())
                    .isNull();
        }
    }

    @Test
    void productionControllersContainNoLegacyRoleExpressions() throws IOException {
        Path mainSourceRoot = Path.of("src", "main", "java");
        List<String> controllerSources;
        try (Stream<Path> files = Files.walk(mainSourceRoot)) {
            controllerSources = files
                    .filter(path -> path.toString().endsWith(".java"))
                    .map(PermissionRegistryContractTest::readStringUnchecked)
                    .filter(source -> source.contains("@RestController"))
                    .toList();
        }
        assertThat(controllerSources).isNotEmpty();
        for (String source : controllerSources) {
            assertThat(source)
                    .doesNotContain("hasRole(")
                    .doesNotContain("hasAnyRole(");
        }
    }

    private static String readStringUnchecked(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to read " + path, exception);
        }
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

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> readContractOperations() {
        Map<String, Object> document;
        try {
            document = new Yaml().load(Files.readString(CONTRACT_PATH, StandardCharsets.UTF_8));
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to read OpenAPI contract: " + CONTRACT_PATH, exception);
        }
        Map<String, Object> paths = (Map<String, Object>) document.get("paths");
        Map<String, Map<String, Object>> operations = new LinkedHashMap<>();
        for (Map.Entry<String, Object> pathEntry : paths.entrySet()) {
            Map<String, Object> pathItem = (Map<String, Object>) pathEntry.getValue();
            for (String method : HTTP_METHODS) {
                if (pathItem.containsKey(method)) {
                    operations.put(
                            method.toUpperCase() + " " + pathEntry.getKey(),
                            (Map<String, Object>) pathItem.get(method));
                }
            }
        }
        return operations;
    }
}