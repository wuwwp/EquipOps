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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.equipops.shared.contract.ContractRouteChecker.CheckResult;
import com.equipops.testsupport.TestTransactionRunner;

import org.yaml.snakeyaml.Yaml;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-jwt-secret-at-least-32-bytes-long"
        })
@Import(OpenApiContractConsistencyTest.TestConfig.class)
class OpenApiContractConsistencyTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner() {
            return new TestTransactionRunner();
        }
    }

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

    @Test
    @SuppressWarnings("unchecked")
    void contractDeclaresCommonErrorResponsesAndNewErrorCodes() throws Exception {
        Map<String, Object> document = readContractDocument();
        Map<String, Object> components = (Map<String, Object>) document.get("components");
        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
        Map<String, Object> responses = (Map<String, Object>) components.get("responses");
        Map<String, Object> errorCode = (Map<String, Object>) schemas.get("ErrorCode");
        List<String> codes = (List<String>) errorCode.get("enum");
        assertThat(codes).hasSize(27)
                .contains("NOT_ACCEPTABLE", "UNSUPPORTED_MEDIA_TYPE", "METHOD_NOT_ALLOWED",
                        "INTERNAL_ERROR", "STOCK_LIMIT_EXCEEDED");

        for (String responseName : List.of(
                "MethodNotAllowed", "NotAcceptable", "UnsupportedMediaType", "InternalError")) {
            assertThat(responses).containsKey(responseName);
            Map<String, Object> response = (Map<String, Object>) responses.get(responseName);
            Map<String, Object> jsonContent = (Map<String, Object>) ((Map<String, Object>) response.get("content"))
                    .get("application/json");
            Map<String, Object> schema = (Map<String, Object>) jsonContent.get("schema");
            assertThat(schema.get("$ref")).isEqualTo("#/components/schemas/ErrorResponse");
        }

        Map<String, Object> paths = (Map<String, Object>) document.get("paths");
        int requestBodyOperations = 0;
        for (Map.Entry<String, Object> pathEntry : paths.entrySet()) {
            Map<String, Object> pathItem = (Map<String, Object>) pathEntry.getValue();
            for (String method : List.of("get", "post", "put", "patch", "delete")) {
                if (!pathItem.containsKey(method)) {
                    continue;
                }
                Map<String, Object> operation = (Map<String, Object>) pathItem.get(method);
                Map<String, Object> responsesMap = (Map<String, Object>) operation.get("responses");
                assertThat(responsesMap).containsKeys("405", "406", "415", "500");
                if (operation.containsKey("requestBody")) {
                    requestBodyOperations++;
                }
                if ("/api/integrations/alarms".equals(pathEntry.getKey()) && "post".equals(method)) {
                    assertThat(responsesMap).containsKey("404");
                }
            }
        }
        assertThat(requestBodyOperations).isEqualTo(18);
    }

    @Test
    @SuppressWarnings("unchecked")
    void jsonBodyRoutesRegisteredInMediaFilterMatchOpenApiRequestBodies() {
        Map<String, Object> document = readContractDocument();
        Map<String, Object> paths = (Map<String, Object>) document.get("paths");
        Set<String> contractJsonBodyRoutes = new TreeSet<>();
        for (Map.Entry<String, Object> pathEntry : paths.entrySet()) {
            Map<String, Object> pathItem = (Map<String, Object>) pathEntry.getValue();
            for (String method : List.of("get", "post", "put", "patch", "delete")) {
                if (!pathItem.containsKey(method)) {
                    continue;
                }
                Map<String, Object> operation = (Map<String, Object>) pathItem.get(method);
                if (!operation.containsKey("requestBody")) {
                    continue;
                }
                Map<String, Object> requestBody = (Map<String, Object>) operation.get("requestBody");
                Map<String, Object> content = (Map<String, Object>) requestBody.get("content");
                assertThat(content)
                        .as("%s %s requestBody content", method.toUpperCase(), pathEntry.getKey())
                        .containsKey("application/json");
                contractJsonBodyRoutes.add(method.toUpperCase() + " " + pathEntry.getKey());
            }
        }
        assertThat(contractJsonBodyRoutes).hasSize(18);
        assertThat(com.equipops.shared.web.ApiMediaTypeFilter.registeredJsonBodyRoutes())
                .containsExactlyInAnyOrderElementsOf(contractJsonBodyRoutes);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readContractDocument() {
        try {
            return new Yaml().load(Files.readString(CONTRACT_PATH, StandardCharsets.UTF_8));
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to read OpenAPI contract: " + CONTRACT_PATH, exception);
        }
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
