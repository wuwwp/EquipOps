package com.equipops.agent;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.equipops.shared.web.TraceIdFilter;

/**
 * Python Agent 的 HTTP 传输适配器，只负责有界调用、错误映射与 trace 透传；
 * 指标由 {@link ObservedPythonAgentClient} 在边界装饰器中统一记录。
 */
public class HttpPythonAgentClient implements PythonAgentClient {

    private static final Logger log = LoggerFactory.getLogger(HttpPythonAgentClient.class);
    private static final int MAX_CONNECT_ATTEMPTS = 2;
    private static final long CONNECT_RETRY_DELAY_MS = 250L;

    private final URI adviseUri;
    private final HttpClient httpClient;
    private final long connectRetryDelayMs;

    public HttpPythonAgentClient(AgentAdviceProperties properties) {
        this(properties, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .version(HttpClient.Version.HTTP_1_1)
                .build(), CONNECT_RETRY_DELAY_MS);
    }

    HttpPythonAgentClient(AgentAdviceProperties properties, HttpClient httpClient, long connectRetryDelayMs) {
        String base = properties.baseUrl();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        this.adviseUri = URI.create(base + "/advise");
        this.httpClient = httpClient;
        this.connectRetryDelayMs = Math.max(0L, connectRetryDelayMs);
    }

    @Override
    public PythonResponse advise(String requestJson, String internalToken, long timeoutMillis) {
        String traceId = TraceIdFilter.currentTraceId();
        for (int attempt = 1; ; attempt++) {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(adviseUri)
                    .timeout(Duration.ofMillis(Math.max(1L, timeoutMillis)))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("X-Internal-Token", internalToken == null ? "" : internalToken);
            if (traceId != null && !traceId.isBlank()) {
                requestBuilder.header(TraceIdFilter.TRACE_ID_HEADER, traceId);
            }
            HttpRequest request = requestBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
                    .build();
            try {
                return send(request);
            } catch (HttpConnectTimeoutException exception) {
                log.warn("Python agent connect timed out [reason={}]", exception.getClass().getSimpleName());
                throw new PythonAgentException(PythonAgentException.Kind.UNREACHABLE, null,
                        "python connect timed out");
            } catch (HttpTimeoutException exception) {
                throw new PythonAgentException(PythonAgentException.Kind.TIMEOUT, null,
                        "python service timed out");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new PythonAgentException(PythonAgentException.Kind.UNREACHABLE, null,
                        "python call interrupted");
            } catch (ConnectException | NoRouteToHostException exception) {
                // A failed TCP connect means the request body was never delivered, so one retry is safe.
                if (attempt < MAX_CONNECT_ATTEMPTS) {
                    log.warn("Python agent connect failed, retrying once [attempt={} reason={}]",
                            attempt, exception.getClass().getSimpleName());
                    if (!sleepBeforeConnectRetry()) {
                        throw new PythonAgentException(PythonAgentException.Kind.UNREACHABLE, null,
                                "python call interrupted");
                    }
                    continue;
                }
                log.warn("Python agent call failed [reason={}]", exception.getClass().getSimpleName());
                throw new PythonAgentException(PythonAgentException.Kind.UNREACHABLE, null,
                        "python service unreachable");
            } catch (IOException exception) {
                log.warn("Python agent call failed [reason={}]", exception.getClass().getSimpleName());
                throw new PythonAgentException(PythonAgentException.Kind.UNREACHABLE, null,
                        "python service unreachable");
            }
        }
    }

    private PythonResponse send(HttpRequest request) throws IOException, InterruptedException {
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
    }

    private boolean sleepBeforeConnectRetry() {
        if (connectRetryDelayMs == 0L) {
            return true;
        }
        try {
            Thread.sleep(connectRetryDelayMs);
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}