package com.equipops.telemetry.ws;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import com.equipops.telemetry.TelemetryQueryService;
import com.equipops.telemetry.web.TelemetryAlarmPushResponse;
import com.equipops.telemetry.web.TelemetryItemResponse;

import tools.jackson.databind.json.JsonMapper;

/**
 * Single-instance in-memory WebSocket session registry and JSON frame
 * broadcaster. All sends go through ConcurrentWebSocketSessionDecorator because
 * WebSocketSession.sendMessage is not safe for concurrent writers.
 */
@Component
public class TelemetryWebSocketHub {

    private static final Logger log = LoggerFactory.getLogger(TelemetryWebSocketHub.class);
    private static final int SEND_TIME_LIMIT_MS = 5000;
    private static final int BUFFER_SIZE_LIMIT_BYTES = 64 * 1024;

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final TelemetryQueryService telemetryQueryService;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public TelemetryWebSocketHub(TelemetryQueryService telemetryQueryService,
                                 JsonMapper jsonMapper,
                                 Clock clock) {
        this.telemetryQueryService = telemetryQueryService;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    public void register(WebSocketSession rawSession) {
        WebSocketSession decorated = new ConcurrentWebSocketSessionDecorator(
                rawSession, SEND_TIME_LIMIT_MS, BUFFER_SIZE_LIMIT_BYTES);
        sessions.put(rawSession.getId(), decorated);
        try {
            send(decorated, "snapshot", telemetryQueryService.latest());
        } catch (RuntimeException exception) {
            log.warn("Failed to send telemetry snapshot to session {}: {}",
                    rawSession.getId(), exception.getMessage());
            remove(rawSession.getId());
        }
    }

    public void remove(String sessionId) {
        WebSocketSession session = sessions.remove(sessionId);
        if (session != null && session.isOpen()) {
            try {
                session.close(CloseStatus.NORMAL);
            } catch (IOException exception) {
                log.debug("Failed to close telemetry session {}: {}", sessionId, exception.getMessage());
            }
        }
    }

    public void publishTelemetry(TelemetryItemResponse item) {
        broadcast("telemetry", item);
    }

    public void publishAlarm(TelemetryAlarmPushResponse event) {
        broadcast("alarm", event);
    }

    public int sessionCount() {
        return sessions.size();
    }

    private void broadcast(String type, Object data) {
        if (sessions.isEmpty()) {
            return;
        }
        String payload;
        try {
            payload = jsonMapper.writeValueAsString(
                    new SocketFrame(type, clock.instant().truncatedTo(ChronoUnit.MILLIS), data));
        } catch (RuntimeException exception) {
            log.error("Failed to serialize telemetry WebSocket frame type={}", type, exception);
            return;
        }
        sessions.values().forEach(session -> {
            if (!session.isOpen()) {
                sessions.remove(session.getId());
                return;
            }
            try {
                session.sendMessage(new TextMessage(payload));
            } catch (IOException | RuntimeException exception) {
                log.debug("Dropping telemetry session {} after send failure: {}",
                        session.getId(), exception.getMessage());
                sessions.remove(session.getId());
                try {
                    session.close(CloseStatus.SESSION_NOT_RELIABLE);
                } catch (IOException ignored) {
                    // session already unusable
                }
            }
        });
    }

    private void send(WebSocketSession session, String type, Object data) {
        try {
            String payload = jsonMapper.writeValueAsString(
                    new SocketFrame(type, clock.instant().truncatedTo(ChronoUnit.MILLIS), data));
            session.sendMessage(new TextMessage(payload));
        } catch (IOException exception) {
            throw new IllegalStateException("WebSocket send failed", exception);
        }
    }

    public record SocketFrame(String type, Instant sent_at, Object data) {
    }
}