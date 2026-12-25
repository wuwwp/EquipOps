package com.equipops.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;

import com.equipops.shared.web.TraceIdFilter;

class HttpPythonAgentClientTest {

    @AfterEach
    void clearTraceId() {
        MDC.remove(TraceIdFilter.TRACE_ID_MDC_KEY);
    }

    private static AgentAdviceProperties properties() {
        return new AgentAdviceProperties(
                "http://agent:8000", 90_000L, 10_000L, 120, "ai-context-v1");
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(int statusCode, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.body()).thenReturn(body);
        return response;
    }

    @Test
    @SuppressWarnings("unchecked")
    void propagatesTraceIdHeaderFromMdc() throws Exception {
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "trace-java-agent-0001");
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> stubResponse = response(200, "{\"status\":\"ok\"}");
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        when(httpClient.send(requestCaptor.capture(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(stubResponse);

        HttpPythonAgentClient client = new HttpPythonAgentClient(properties(), httpClient, 0L);
        client.advise("{}", "token", 5_000L);

        assertThat(requestCaptor.getValue().headers().firstValue(TraceIdFilter.TRACE_ID_HEADER))
                .contains("trace-java-agent-0001");
    }

    @Test
    @SuppressWarnings("unchecked")
    void connectFailureRetriesOnceAndSucceeds() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenThrow(new ConnectException("Connection refused"))
                .thenReturn(response(200, "{\"status\":\"ok\"}"));

        HttpPythonAgentClient client = new HttpPythonAgentClient(properties(), httpClient, 1L);
        PythonAgentClient.PythonResponse result = client.advise("{}", "token", 5_000L);

        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.body()).isEqualTo("{\"status\":\"ok\"}");
        verify(httpClient, times(2))
                .send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void connectFailureTwiceThrowsUnreachableAfterSingleRetry() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenThrow(new ConnectException("Connection refused"));

        HttpPythonAgentClient client = new HttpPythonAgentClient(properties(), httpClient, 1L);

        assertThatThrownBy(() -> client.advise("{}", "token", 5_000L))
                .isInstanceOf(PythonAgentClient.PythonAgentException.class)
                .extracting(exception -> ((PythonAgentClient.PythonAgentException) exception).kind())
                .isEqualTo(PythonAgentClient.PythonAgentException.Kind.UNREACHABLE);
        verify(httpClient, times(2))
                .send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void noRouteToHostIsTreatedAsConnectFailure() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenThrow(new NoRouteToHostException("No route to host"))
                .thenReturn(response(200, "{\"status\":\"ok\"}"));

        HttpPythonAgentClient client = new HttpPythonAgentClient(properties(), httpClient, 1L);

        assertThat(client.advise("{}", "token", 5_000L).statusCode()).isEqualTo(200);
        verify(httpClient, times(2))
                .send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void connectTimeoutIsNotRetriedAndMapsUnreachable() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenThrow(new HttpConnectTimeoutException("connect timed out"));

        HttpPythonAgentClient client = new HttpPythonAgentClient(properties(), httpClient, 1L);

        assertThatThrownBy(() -> client.advise("{}", "token", 5_000L))
                .isInstanceOf(PythonAgentClient.PythonAgentException.class)
                .extracting(exception -> ((PythonAgentClient.PythonAgentException) exception).kind())
                .isEqualTo(PythonAgentClient.PythonAgentException.Kind.UNREACHABLE);
        verify(httpClient, times(1))
                .send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void timeoutIsNotRetried() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenThrow(new HttpTimeoutException("request timed out"));

        HttpPythonAgentClient client = new HttpPythonAgentClient(properties(), httpClient, 1L);

        assertThatThrownBy(() -> client.advise("{}", "token", 5_000L))
                .isInstanceOf(PythonAgentClient.PythonAgentException.class)
                .extracting(exception -> ((PythonAgentClient.PythonAgentException) exception).kind())
                .isEqualTo(PythonAgentClient.PythonAgentException.Kind.TIMEOUT);
        verify(httpClient, times(1))
                .send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void otherIoExceptionIsNotRetried() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenThrow(new IOException("connection reset"));

        HttpPythonAgentClient client = new HttpPythonAgentClient(properties(), httpClient, 1L);

        assertThatThrownBy(() -> client.advise("{}", "token", 5_000L))
                .isInstanceOf(PythonAgentClient.PythonAgentException.class)
                .extracting(exception -> ((PythonAgentClient.PythonAgentException) exception).kind())
                .isEqualTo(PythonAgentClient.PythonAgentException.Kind.UNREACHABLE);
        verify(httpClient, times(1))
                .send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }
}