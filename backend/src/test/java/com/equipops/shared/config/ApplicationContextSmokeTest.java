package com.equipops.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;

import com.equipops.shared.web.TraceIdFilter;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "MYSQL_HOST=db.example",
                "MYSQL_PORT=3307",
                "MYSQL_DATABASE=equipops_test",
                "MYSQL_USER=tester",
                "MYSQL_PASSWORD=db-secret",
                "JWT_SECRET=test-jwt-secret-at-least-32-bytes-long",
                "JWT_SECRET_PREVIOUS=previous-secret",
                "DEMO_PASSWORD=demo-password",
                "RAG_ALLOWLIST_FILE=/tmp/allowlist.json",
                "AGENT_INTERNAL_TOKEN=test-internal-token",
                "ATTACHMENT_STORAGE_PATH=/tmp/attachments",
                "ALARM_API_KEY=test-alarm-key",
                "ALARM_API_KEY_PREVIOUS=old-alarm-key"
        })
class ApplicationContextSmokeTest {

    record Sample(Instant occurredAt, BigDecimal quantity) {
    }

    @LocalServerPort
    private int port;

    @Autowired
    private Environment environment;

    @Autowired
    private EquipOpsProperties properties;

    @Autowired
    private Clock clock;

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void contextStartsWithLocalWebConfiguration() {
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(properties.auth().jwtSecret()).isEqualTo("test-jwt-secret-at-least-32-bytes-long");
        assertThat(properties.auth().jwtSecretPrevious()).isEqualTo("previous-secret");
        assertThat(properties.demo().password()).isEqualTo("demo-password");
        assertThat(properties.agent().internalToken()).isEqualTo("test-internal-token");
        assertThat(properties.agent().allowlistFile()).isEqualTo("/tmp/allowlist.json");
        assertThat(properties.storage().attachmentPath()).isEqualTo("/tmp/attachments");
        assertThat(properties.alarm().apiKey()).isEqualTo("test-alarm-key");
        assertThat(properties.alarm().apiKeyPrevious()).isEqualTo("old-alarm-key");
    }

    @Test
    void environmentVariablesMapToDatasourceAndFlywayConfiguration() {
        assertThat(environment.getProperty("spring.datasource.url"))
                .contains("jdbc:mysql://db.example:3307/equipops_test");
        assertThat(environment.getProperty("spring.datasource.username")).isEqualTo("tester");
        assertThat(environment.getProperty("spring.datasource.password")).isEqualTo("db-secret");
        assertThat(environment.getProperty("spring.flyway.enabled")).isEqualTo("true");
        assertThat(environment.getProperty("spring.flyway.locations")).isEqualTo("classpath:db/migration");
    }

    @Test
    void autoConfiguredJsonMapperUsesBaseConventions() {
        String json = jsonMapper.writeValueAsString(
                new Sample(Instant.parse("2026-12-17T01:00:00Z"), new BigDecimal("3.00")));

        assertThat(json).isEqualTo("{\"occurredAt\":\"2026-12-17T01:00:00Z\",\"quantity\":\"3.00\"}");
    }

    @Test
    void actuatorHealthRespondsWithTraceIdHeader() throws Exception {
        HttpResponse<String> response = get("/actuator/health");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue(TraceIdFilter.TRACE_ID_HEADER)).isPresent();
    }

    @Test
    void unknownPathReturnsErrorSkeletonWithTraceId() throws Exception {
        HttpResponse<String> response = get("/api/does-not-exist");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue(TraceIdFilter.TRACE_ID_HEADER)).isPresent();
        String traceId = response.headers().firstValue(TraceIdFilter.TRACE_ID_HEADER).orElseThrow();
        assertThat(response.body()).contains("\"trace_id\":\"" + traceId + "\"");
        assertThat(response.body()).contains("\"code\":\"NOT_FOUND\"");
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
