package com.equipops.telemetry.ws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import com.equipops.shared.security.SessionIdGenerator;
import com.equipops.shared.security.SessionService;
import com.equipops.shared.security.SessionService.SessionRevokedEvent;
import com.equipops.shared.security.SessionService.TelemetryAccess;
import com.equipops.telemetry.TelemetryQueryService;
import com.equipops.telemetry.web.TelemetryAlarmPushResponse;
import com.equipops.telemetry.web.TelemetryItemResponse;
import com.equipops.telemetry.web.TelemetryLatestResponse;

import tools.jackson.databind.json.JsonMapper;

class TelemetryWebSocketHubTest {

    private static final Instant NOW = Instant.parse("2026-12-26T01:00:00Z");
    private static final String HASH = SessionIdGenerator.hash(SessionIdGenerator.generate());

    private SessionService sessionService;
    private TelemetryQueryService telemetryQueryService;
    private TelemetryWebSocketHub hub;

    @BeforeEach
    void setUp() {
        sessionService = mock(SessionService.class);
        telemetryQueryService = mock(TelemetryQueryService.class);
        when(telemetryQueryService.latest()).thenReturn(
                new TelemetryLatestResponse(NOW, 30, List.of()));
        hub = new TelemetryWebSocketHub(
                telemetryQueryService, JsonMapper.builder().build(),
                Clock.fixed(NOW, ZoneOffset.UTC), sessionService);
    }

    @Test
    void activeConnectionReceivesSnapshotOnceThenBroadcasts() throws Exception {
        WebSocketSession raw = rawSession("ws-1", HASH);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenReturn(TelemetryAccess.ACTIVE);

        hub.register(raw);

        assertThat(hub.sessionCount()).isEqualTo(1);
        assertThat(hub.pendingCount()).isZero();
        ArgumentCaptor<TextMessage> messages = ArgumentCaptor.forClass(TextMessage.class);
        verify(raw).sendMessage(messages.capture());
        assertThat(messages.getValue().getPayload()).contains("\"type\":\"snapshot\"");

        hub.publishTelemetry(sampleItem());
        verify(raw, times(2)).sendMessage(messages.capture());
        assertThat(messages.getValue().getPayload()).contains("\"type\":\"telemetry\"");
        assertThat(messages.getValue().getPayload()).contains("\"equipment_id\":100");
    }

    @Test
    void invalidNoPermissionAndDatabaseErrorCloseWithMappedCodes() throws Exception {
        WebSocketSession invalid = rawSession("ws-invalid", HASH);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenReturn(TelemetryAccess.INVALID);
        hub.register(invalid);
        verifyClosedWith(invalid, 4401, "SESSION_INVALID");

        WebSocketSession noPermission = rawSession("ws-forbidden", HASH);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenReturn(TelemetryAccess.NO_PERMISSION);
        hub.register(noPermission);
        verifyClosedWith(noPermission, 4403, "FORBIDDEN");

        WebSocketSession error = rawSession("ws-error", HASH);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenThrow(new IllegalStateException("db down"));
        hub.register(error);
        verifyClosedWith(error, 1011, null);

        verify(invalid, never()).sendMessage(any());
        verify(noPermission, never()).sendMessage(any());
        verify(error, never()).sendMessage(any());
        assertThat(hub.sessionCount()).isZero();
        assertThat(hub.pendingCount()).isZero();
    }

    @Test
    void revocationWhileRecheckIsInFlightClosesPendingConnectionWithoutSnapshot() throws Exception {
        WebSocketSession raw = rawSession("ws-pending", HASH);
        CountDownLatch checkEntered = new CountDownLatch(1);
        CountDownLatch releaseCheck = new CountDownLatch(1);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenAnswer(invocation -> {
            checkEntered.countDown();
            assertThat(releaseCheck.await(5, TimeUnit.SECONDS)).isTrue();
            return TelemetryAccess.ACTIVE;
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> registration = pool.submit(() -> hub.register(raw));
            assertThat(checkEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(hub.pendingCount()).isEqualTo(1);
            assertThat(hub.sessionCount()).isZero();
            hub.publishTelemetry(sampleItem());
            verify(raw, never()).sendMessage(any());

            hub.onSessionRevoked(new SessionRevokedEvent(List.of(HASH)));
            releaseCheck.countDown();
            registration.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        verify(raw, never()).sendMessage(any());
        verifyClosedWith(raw, 4401, "SESSION_INVALID");
        assertThat(hub.pendingCount()).isZero();
        assertThat(hub.sessionCount()).isZero();
    }

    @Test
    void pendingConnectionNeverReceivesBroadcastFrames() throws Exception {
        WebSocketSession raw = rawSession("ws-pending-broadcast", HASH);
        CountDownLatch checkEntered = new CountDownLatch(1);
        CountDownLatch releaseCheck = new CountDownLatch(1);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenAnswer(invocation -> {
            checkEntered.countDown();
            assertThat(releaseCheck.await(5, TimeUnit.SECONDS)).isTrue();
            return TelemetryAccess.ACTIVE;
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> registration = pool.submit(() -> hub.register(raw));
            assertThat(checkEntered.await(5, TimeUnit.SECONDS)).isTrue();
            hub.publishTelemetry(sampleItem());
            hub.publishAlarm(new TelemetryAlarmPushResponse(
                    "triggered", 100L, "CP-01-001", "overheat", "排气温度高",
                    null, null, null, 1, null, NOW));
            verify(raw, never()).sendMessage(any());

            releaseCheck.countDown();
            registration.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        // Only the activation snapshot is delivered; the earlier broadcasts were skipped.
        verify(raw, times(1)).sendMessage(argThat((TextMessage message) ->
                message.getPayload().contains("\"type\":\"snapshot\"")));
    }

    @Test
    void recheckDeduplicatesHashesAndClosesInvalidSessions() throws Exception {
        WebSocketSession first = rawSession("ws-tab-1", HASH);
        WebSocketSession second = rawSession("ws-tab-2", HASH);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenReturn(TelemetryAccess.ACTIVE);
        hub.register(first);
        hub.register(second);
        assertThat(hub.sessionCount()).isEqualTo(2);

        clearInvocations(sessionService);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenReturn(TelemetryAccess.INVALID);
        hub.recheckSessions();

        verify(sessionService, times(1)).checkTelemetryAccess(HASH, NOW);
        verifyClosedWith(first, 4401, "SESSION_INVALID");
        verifyClosedWith(second, 4401, "SESSION_INVALID");
        assertThat(hub.sessionCount()).isZero();
    }

    @Test
    void recheckClosesPermissionLossWith4403AndDatabaseErrorWith1011() throws Exception {
        WebSocketSession forbidden = rawSession("ws-recheck-403", HASH);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenReturn(TelemetryAccess.ACTIVE);
        hub.register(forbidden);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenReturn(TelemetryAccess.NO_PERMISSION);
        hub.recheckSessions();
        verifyClosedWith(forbidden, 4403, "FORBIDDEN");

        WebSocketSession error = rawSession("ws-recheck-1011", HASH);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenReturn(TelemetryAccess.ACTIVE);
        hub.register(error);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenThrow(new IllegalStateException("db down"));
        hub.recheckSessions();
        verifyClosedWith(error, 1011, null);
        assertThat(hub.sessionCount()).isZero();
    }

    @Test
    void scheduledRecheckSwallowsUnexpectedFailuresAndRemovedSessionStopsReceivingFrames() throws Exception {
        WebSocketSession raw = rawSession("ws-remove", HASH);
        when(sessionService.checkTelemetryAccess(HASH, NOW)).thenReturn(TelemetryAccess.ACTIVE);
        hub.register(raw);
        hub.remove(raw.getId());
        assertThat(hub.sessionCount()).isZero();
        hub.publishTelemetry(sampleItem());
        verify(raw, times(1)).sendMessage(any());

        when(sessionService.checkTelemetryAccess(any(), any())).thenReturn(TelemetryAccess.ACTIVE);
        hub.scheduledRecheck();
    }

    @Test
    void registrationMissingAttributesClosesWith4401() throws Exception {
        WebSocketSession raw = mock(WebSocketSession.class);
        when(raw.getId()).thenReturn("ws-bad");
        when(raw.isOpen()).thenReturn(true);
        when(raw.getAttributes()).thenReturn(new HashMap<>());

        hub.register(raw);

        verifyClosedWith(raw, 4401, "SESSION_INVALID");
    }

    private static WebSocketSession rawSession(String id, String hash) {
        WebSocketSession raw = mock(WebSocketSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(TelemetryHandshakeInterceptor.ATTR_SESSION_HASH, hash);
        attributes.put(TelemetryHandshakeInterceptor.ATTR_USER_ID, 7L);
        attributes.put(TelemetryHandshakeInterceptor.ATTR_USERNAME, "operator1");
        attributes.put(TelemetryHandshakeInterceptor.ATTR_ROLE, "operator");
        when(raw.getId()).thenReturn(id);
        when(raw.isOpen()).thenReturn(true);
        when(raw.getAttributes()).thenReturn(attributes);
        return raw;
    }

    private static void verifyClosedWith(WebSocketSession raw, int code, String reason) throws Exception {
        verify(raw).close(argThat((CloseStatus status) ->
                status != null && status.getCode() == code
                        && (reason == null || reason.equals(status.getReason()))));
    }

    private static TelemetryItemResponse sampleItem() {
        return new TelemetryItemResponse(
                100L, "CP-01-001", "1号空压机", "running", true,
                NOW, NOW, null, null, null, null, "running", 0, false);
    }
}