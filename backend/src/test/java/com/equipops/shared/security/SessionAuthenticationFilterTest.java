package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;

import tools.jackson.databind.json.JsonMapper;

class SessionAuthenticationFilterTest {

    private static final String RAW = SessionIdGenerator.generate();

    private SessionService sessionService;
    private SessionCookieService cookieService;
    private JsonMapper jsonMapper;
    private SessionAuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        sessionService = mock(SessionService.class);
        cookieService = mock(SessionCookieService.class);
        jsonMapper = JsonMapper.builder().build();
        filter = new SessionAuthenticationFilter(sessionService, cookieService, jsonMapper);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void databaseFailureFailsClosedWithUnified500Envelope() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/auth/me");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean();
        when(cookieService.readSessionId(request)).thenReturn(RAW);
        when(sessionService.authenticate(RAW, false)).thenThrow(new IllegalStateException("db down"));

        filter.doFilter(request, response, (req, res) -> chainCalled.set(true));

        assertThat(chainCalled).isFalse();
        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentType()).startsWith("application/json");
        @SuppressWarnings("unchecked")
        Map<String, Object> body = jsonMapper.readValue(
                new String(response.getContentAsByteArray(), StandardCharsets.UTF_8), Map.class);
        assertThat(body).containsEntry("code", "INTERNAL_ERROR");
        assertThat(body).containsKey("message");
        assertThat(body).containsKey("trace_id");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void machineAlarmPathSkipsSessionLookupEntirely() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/integrations/alarms");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean();

        filter.doFilter(request, response, (req, res) -> chainCalled.set(true));

        assertThat(chainCalled).isTrue();
        verify(cookieService, never()).readSessionId(request);
        verify(sessionService, never()).authenticate(RAW, false);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void validSessionSetsAuthenticatedPrincipalAndPassesPassiveFlag() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/auth/me");
        request.addHeader(SessionSecuritySettings.PASSIVE_HEADER_NAME, "1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        SessionUserPrincipal principal = SessionIdGenerator.principal(
                7L, "operator1", "演示操作工", Role.OPERATOR, "workshop_1", "a".repeat(64));
        when(cookieService.readSessionId(request)).thenReturn(RAW);
        when(sessionService.authenticate(RAW, true)).thenReturn(Optional.of(principal));
        AtomicReference<Authentication> captured = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) ->
                captured.set(SecurityContextHolder.getContext().getAuthentication()));

        Authentication authentication = captured.get();
        assertThat(authentication).isNotNull();
        assertThat(authentication.isAuthenticated()).isTrue();
        assertThat(authentication.getPrincipal()).isEqualTo(principal);
        assertThat(authentication.getAuthorities())
                .extracting(authority -> authority.getAuthority())
                .contains("ROLE_OPERATOR");
    }

    @Test
    void invalidSessionLeavesRequestAnonymousAndDoesNotWriteResponse() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/auth/me");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(cookieService.readSessionId(request)).thenReturn(RAW);
        when(sessionService.authenticate(RAW, false)).thenReturn(Optional.empty());
        AtomicBoolean chainCalled = new AtomicBoolean();

        filter.doFilter(request, response, (req, res) -> {
            chainCalled.set(true);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        });

        assertThat(chainCalled).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsByteArray()).isEmpty();
    }
}