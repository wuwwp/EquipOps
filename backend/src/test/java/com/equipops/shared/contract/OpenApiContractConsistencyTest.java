package com.equipops.shared.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.equipops.shared.contract.ContractRouteChecker.CheckResult;

import org.yaml.snakeyaml.Yaml;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-jwt-secret-at-least-32-bytes-long"
        })
class OpenApiContractConsistencyTest {

    private static final Path CONTRACT_PATH = Path.of("..", "openapi", "equipops-v1.yaml");

    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @Test
    void implementedApiRoutesMustBeDeclaredInContract() {
        Set<String> contractOperations = readContractOperations();
        assertThat(contractOperations).hasSize(36);

        Set<String> implementedRoutes = implementedApiRoutes();
        CheckResult result = ContractRouteChecker.compare(contractOperations, implementedRoutes);
        assertThat(result.extraRoutes())
                .as("实现中的 /api 路由必须已在 OpenAPI 契约中声明；当前未实现的契约操作允许在非严格模式 pending")
                .isEmpty();

        boolean strict = Boolean.getBoolean("contract.strict");
        if (strict) {
            assertThat(result.missingRoutes())
                    .as("严格模式下契约中的操作必须全部实现")
                    .isEmpty();
        }
    }

    @Test
    void checkerDetectsImplementedRouteDrift() {
        Set<String> contract = Set.of("GET /api/a", "POST /api/b");
        Set<String> implemented = Set.of("GET /api/a", "POST /api/b", "DELETE /api/c");

        CheckResult result = ContractRouteChecker.compare(contract, implemented);
        assertThat(result.extraRoutes()).containsExactly("DELETE /api/c");
        assertThat(result.missingRoutes()).isEmpty();
        assertThatThrownBy(() -> ContractRouteChecker.requireNoDrift(contract, implemented, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DELETE /api/c");
    }

    @Test
    void checkerDetectsMissingContractOperationInStrictMode() {
        Set<String> contract = Set.of("GET /api/a", "POST /api/b");
        Set<String> implemented = Set.of("GET /api/a");

        CheckResult result = ContractRouteChecker.compare(contract, implemented);
        assertThat(result.missingRoutes()).containsExactly("POST /api/b");
        assertThatThrownBy(() -> ContractRouteChecker.requireNoDrift(contract, implemented, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("POST /api/b");
        assertThatCode(() -> ContractRouteChecker.requireNoDrift(contract, implemented, true))
                .doesNotThrowAnyException();
    }

    @Test
    void checkerPassesMatchingInventory() {
        Set<String> contract = Set.of("GET /api/a", "POST /api/b");
        CheckResult result = ContractRouteChecker.compare(contract, contract);
        assertThat(result.extraRoutes()).isEmpty();
        assertThat(result.missingRoutes()).isEmpty();
        assertThatCode(() -> ContractRouteChecker.requireNoDrift(contract, contract, false))
                .doesNotThrowAnyException();
    }

    @SuppressWarnings("unchecked")
    private static Set<String> readContractOperations() {
        try {
            String yamlText = Files.readString(CONTRACT_PATH, StandardCharsets.UTF_8);
            Map<String, Object> document = new Yaml().load(yamlText);
            Map<String, Object> paths = (Map<String, Object>) document.get("paths");
            Set<String> operations = new TreeSet<>();
            for (Map.Entry<String, Object> pathEntry : paths.entrySet()) {
                Map<String, Object> pathItem = (Map<String, Object>) pathEntry.getValue();
                for (String method : List.of("get", "post", "put", "patch", "delete")) {
                    if (pathItem.containsKey(method)) {
                        operations.add(method.toUpperCase() + " " + pathEntry.getKey());
                    }
                }
            }
            return operations;
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to read OpenAPI contract: " + CONTRACT_PATH, exception);
        }
    }

    private Set<String> implementedApiRoutes() {
        Set<String> routes = new TreeSet<>();
        for (Map.Entry<RequestMappingInfo, ?> entry : requestMappingHandlerMapping.getHandlerMethods().entrySet()) {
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
                    routes.add(method.name() + " " + pattern);
                }
            }
        }
        return routes;
    }
}
