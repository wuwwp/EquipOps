package com.equipops.agent;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class HttpPythonAgentClient implements PythonAgentClient {

    private static final Logger log = LoggerFactory.getLogger(HttpPythonAgentClient.class);

    private final URI adviseUri;
    private final HttpClient httpClient;

    public HttpPythonAgentClient(AgentAdviceProperties properties) {
        String base = properties.baseUrl();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        this.adviseUri = URI.create(base + "/advise");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    @Override
    public PythonResponse advise(String requestJson, String internalToken, long timeoutMillis) {
        HttpRequest request = HttpRequest.newBuilder(adviseUri)
                .timeout(Duration.ofMillis(Math.max(1L, timeoutMillis)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("X-Internal-Token", internalToken == null ? "" : internalToken)
                .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status == 401) {
                throw new PythonAgentException(PythonAgentException.Kind.UNAUTHORIZED, status,
                        "python service rejected internal token");
            }
            if (status != 200) {
                throw new PythonAgentException(PythonAgentException.Kind.NON_200, status,
                        "python service returned non-200 status");
            }
            String body = response.body();
            if (body == null || body.isBlank()) {
                throw new PythonAgentException(PythonAgentException.Kind.INVALID_RESPONSE, status,
                        "python service returned empty body");
            }
            return new PythonResponse(status, body);
        } catch (HttpTimeoutException exception) {
            throw new PythonAgentException(PythonAgentException.Kind.TIMEOUT, null, "python service timed out");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new PythonAgentException(PythonAgentException.Kind.UNREACHABLE, null, "python call interrupted");
        } catch (IOException exception) {
            log.warn("Python agent call failed [reason={}]", exception.getClass().getSimpleName());
            throw new PythonAgentException(PythonAgentException.Kind.UNREACHABLE, null, "python service unreachable");
        }
    }
}