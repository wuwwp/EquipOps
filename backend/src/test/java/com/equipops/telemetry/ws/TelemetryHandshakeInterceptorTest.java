package com.equipops.telemetry.ws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.socket.WebSocketHandler;

import com.equipops.shared.security.Role;
import com.equipops.shared.security.SessionCookieService;
import com.equipops.shared.security.SessionIdGenerator;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import com.equipops.shared.security.SessionSecuritySettings;
import com.equipops.shared.security.SessionService;

class TelemetryHandshakeInterceptorTest {

    private static final String RAW = SessionIdGenerator.generate();
    private static final String HASH = SessionIdGenerator.hash(RAW);

    private SessionService sessionService;
    private SessionCookieService cookieService;
    private TelemetryHandshakeInterceptor interceptor;
    private WebSocketHandler handler;

    @BeforeEach
    void setUp() {
        sessionService = mock(SessionService.class);
        cookieService = mock(SessionCookieService.class);
        handler = mock(WebSocketHandler.class);
        interceptor = new TelemetryHandshakeInterceptor(sessionService, cookieService, settings(
                "http://localhost:5173", "https://equipops.example.com"));
    }

    @Test
    void legacyTokenQueryIsRejectedWith400EvenWhenSessionCookieIsValid() {
        MockHttpServletRequest request = request("http://localhost:5173");
        request.setQueryString("token=legacy");
        when(cookieService.readSessionId(request)).thenReturn(RAW);
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean accepted = interceptor.beforeHandshake(
                new ServletServerHttpRequest(request), new ServletServerHttpResponse(response),
                handler, new HashMap<>());

        assertThat(accepted).isFalse();
        assertThat(response.getStatus()).isEqualTo(400);
        verify(sessionService, never()).authenticate(any(), eq(true));
        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    }

    @Test
    void missingSessionCookieReturns401WithoutDatabaseLookup() {
        MockHttpServletRequest request = request("http://localhost:5173");
        when(cookieService.readSessionId(request)).thenReturn(null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean accepted = interceptor.beforeHandshake(
                new ServletServerHttpRequest(request), new ServletServerHttpResponse(response),
                handler, new HashMap<>());

        assertThat(accepted).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        verify(sessionService, never()).authenticate(any(), eq(true));
        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    }

    @Test
    void originMustBeSingleNonNullExactConfiguredOrigin() {
        when(cookieService.readSessionId(any())).thenReturn(RAW);
        assertOriginRejected(request(null), 403);
        MockHttpServletRequest nullOrigin = request(null);
        nullOrigin.addHeader("Origin", "null");
        assertOriginRejected(nullOrigin, 403);
        MockHttpServletRequest multiple = request("http://localhost:5173");
        multiple.addHeader("Origin", "http://localhost:5173");
        assertOriginRejected(multiple, 403);
        assertOriginRejected(request("http://localhost:5174"), 403);
        assertOriginRejected(request("http://evil.example"), 403);
        verify(sessionService, never()).authenticate(any(), eq(true));
    }

    @Test
    void demoWildcardOriginMatchesConfiguredPatternOnly() {
        interceptor = new TelemetryHandshakeInterceptor(sessionService, cookieService,
                settings("http://localhost:*"));
        MockHttpServletRequest request = request("http://localhost:5173");
        when(cookieService.readSessionId(request)).thenReturn(RAW);
        SessionUserPrincipal principal = principal(Role.OPERATOR);
        when(sessionService.authenticate(RAW, true)).thenReturn(Optional.of(principal));
        Map<String, Object> attributes = new HashMap<>();

        assertThat(interceptor.beforeHandshake(new ServletServerHttpRequest(request),
                new ServletServerHttpResponse(new MockHttpServletResponse()), handler, attributes)).isTrue();
        assertThat(attributes).containsEntry(TelemetryHandshakeInterceptor.ATTR_SESSION_HASH, HASH);
        assertThat(attributes).containsEntry(TelemetryHandshakeInterceptor.ATTR_USER_ID, 7L);
        assertThat(attributes).containsEntry(TelemetryHandshakeInterceptor.ATTR_USERNAME, "operator1");
        assertThat(attributes).containsEntry(TelemetryHandshakeInterceptor.ATTR_ROLE, "operator");
    }

    @Test
    void invalidOrExpiredSessionReturns401() {
        MockHttpServletRequest request = request("http://localhost:5173");
        when(cookieService.readSessionId(request)).thenReturn(RAW);
        when(sessionService.authenticate(RAW, true)).thenReturn(Optional.empty());
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean accepted = interceptor.beforeHandshake(
                new ServletServerHttpRequest(request), new ServletServerHttpResponse(response),
                handler, new HashMap<>());

        assertThat(accepted).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void accountWithoutTelemetryReadPermissionReturns403() {
        MockHttpServletRequest request = request("http://localhost:5173");
        when(cookieService.readSessionId(request)).thenReturn(RAW);
        SessionUserPrincipal noPermission = new SessionUserPrincipal(
                7L, "ghost", "无权限", "ghost", "workshop_1", HASH);
        when(sessionService.authenticate(RAW, true)).thenReturn(Optional.of(noPermission));
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean accepted = interceptor.beforeHandshake(
                new ServletServerHttpRequest(request), new ServletServerHttpResponse(response),
                handler, new HashMap<>());

        assertThat(accepted).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
    }

    @Test
    void databaseFailureReturns500AndDoesNotUpgrade() {
        MockHttpServletRequest request = request("http://localhost:5173");
        when(cookieService.readSessionId(request)).thenReturn(RAW);
        when(sessionService.authenticate(RAW, true)).thenThrow(new IllegalStateException("db down"));
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean accepted = interceptor.beforeHandshake(
                new ServletServerHttpRequest(request), new ServletServerHttpResponse(response),
                handler, new HashMap<>());

        assertThat(accepted).isFalse();
        assertThat(response.getStatus()).isEqualTo(500);
    }

    private void assertOriginRejected(MockHttpServletRequest request, int expectedStatus) {
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean accepted = interceptor.beforeHandshake(
                new ServletServerHttpRequest(request), new ServletServerHttpResponse(response),
                handler, new HashMap<>());
        assertThat(accepted).isFalse();
        assertThat(response.getStatus()).isEqualTo(expectedStatus);
    }

    private static MockHttpServletRequest request(String origin) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ws/telemetry");
        if (origin != null) {
            request.addHeader("Origin", origin);
        }
        return request;
    }

    private static SessionSecuritySettings settings(String... origins) {
        return new SessionSecuritySettings(
                "equipops_session", "XSRF-TOKEN", false,
                Duration.ofMinutes(30), Duration.ofHours(12), Duration.ofSeconds(60),
                Duration.ofDays(7), 500, Duration.ofHours(1), Set.of(origins));
    }

    private static SessionUserPrincipal principal(Role role) {
        return SessionIdGenerator.principal(
                7L, "operator1", "演示操作工", role, "workshop_1", HASH);
    }
}