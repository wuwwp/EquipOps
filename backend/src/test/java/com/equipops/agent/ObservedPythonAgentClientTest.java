package com.equipops.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

class ObservedPythonAgentClientTest {

    @Test
    void recordsPrometheusMetricsForOkAndTypedFailure() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        AgentClientMetrics metrics = new AgentClientMetrics(registry);
        ObservedPythonAgentClient okClient = new ObservedPythonAgentClient(
                (requestJson, internalToken, timeoutMillis) -> new PythonAgentClient.PythonResponse(200, "{}"),
                metrics);
        ObservedPythonAgentClient timeoutClient = new ObservedPythonAgentClient(
                (requestJson, internalToken, timeoutMillis) -> {
                    throw new PythonAgentClient.PythonAgentException(
                            PythonAgentClient.PythonAgentException.Kind.TIMEOUT, null, "timeout");
                },
                metrics);

        assertThat(okClient.advise("{}", "token", 5_000L).statusCode()).isEqualTo(200);
        assertThatThrownBy(() -> timeoutClient.advise("{}", "token", 5_000L))
                .isInstanceOf(PythonAgentClient.PythonAgentException.class);

        String scrape = registry.scrape();
        assertThat(scrape).contains("equipops_backend_agent_calls_total{outcome=\"ok\"");
        assertThat(scrape).contains("equipops_backend_agent_calls_total{outcome=\"timeout\"");
        assertThat(scrape).contains("equipops_backend_agent_call_duration_seconds_bucket{outcome=\"ok\"");
        assertThat(scrape).contains("equipops_backend_agent_call_duration_seconds_count{outcome=\"timeout\"");
    }

    @Test
    void unexpectedRuntimeErrorsAreNormalizedInsteadOfLeakingLabels() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        AgentClientMetrics metrics = new AgentClientMetrics(registry);
        ObservedPythonAgentClient client = new ObservedPythonAgentClient(
                (requestJson, internalToken, timeoutMillis) -> {
                    throw new IllegalStateException("secret-body-should-not-be-a-label");
                },
                metrics);

        assertThatThrownBy(() -> client.advise("{}", "token", 5_000L))
                .isInstanceOf(IllegalStateException.class);

        String scrape = registry.scrape();
        assertThat(scrape).contains("equipops_backend_agent_calls_total{outcome=\"unexpected\"");
        assertThat(scrape).doesNotContain("secret-body-should-not-be-a-label");
    }
}