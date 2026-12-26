package com.equipops.telemetry.ws;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import com.equipops.shared.security.SessionService;
import com.equipops.shared.security.SessionService.SessionRevokedEvent;
import com.equipops.shared.security.SessionService.TelemetryAccess;
import com.equipops.telemetry.TelemetryQueryService;
import com.equipops.telemetry.web.TelemetryAlarmPushResponse;
import com.equipops.telemetry.web.TelemetryItemResponse;

import tools.jackson.databind.json.JsonMapper;

/**
 * Single-instance in-memory WebSocket registry with PENDING -> ACTIVE
 * registration, lock-protected revocation, after-commit close and periodic
 * session re-verification. Only ACTIVE sessions ever receive frames.
 */
@Component
public class TelemetryWebSocketHub {

    private static final Logger log = LoggerFactory.getLogger(TelemetryWebSocketHub.class);
    private static final int SEND_TIME_LIMIT_MS = 5000;
    private static final int BUFFER_SIZE_LIMIT_BYTES = 64 * 1024;
    public static final CloseStatus SESSION_INVALID = new CloseStatus(4401, "SESSION_INVALID");
    public static final CloseStatus PERMISSION_INVALID = new CloseStatus(4403, "FORBIDDEN");
    public static final CloseStatus INTERNAL_ERROR = CloseStatus.SERVER_ERROR;

    private enum State {
        PENDING,
        ACTIVE,
        CLOSED
    }

    private static final class Connection {
        private final WebSocketSession session;
        private final String sessionHash;
        private final long userId;
        private final String username;
        private final String role;
        private State state = State.PENDING;

        private Connection(WebSocketSession session, String sessionHash, long userId,
                           String username, String role) {
            this.session = session;
            this.sessionHash = sessionHash;
            this.userId = userId;
            this.username = username;
            this.role = role;
        }
    }

    private final Object lock = new Object();
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();
    private final TelemetryQueryService telemetryQueryService;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final SessionService sessionService;

    public TelemetryWebSocketHub(TelemetryQueryService telemetryQueryService,
                                 JsonMapper jsonMapper,
                                 Clock clock,
                                 SessionService sessionService) {
        this.telemetryQueryService = telemetryQueryService;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.sessionService = sessionService;
    }

    public void register(WebSocketSession rawSession) {
        Object hashAttr = rawSession.getAttributes().get(TelemetryHandshakeInterceptor.ATTR_SESSION_HASH);
        Object userIdAttr = rawSession.getAttributes().get(TelemetryHandshakeInterceptor.ATTR_USER_ID);
        if (!(hashAttr instanceof String sessionHash) || !(userIdAttr instanceof Number userIdNumber)) {
            closeQuietly(rawSession, SESSION_INVALID);
            return;
        }
        String username = String.valueOf(
                rawSession.getAttributes().getOrDefault(TelemetryHandshakeInterceptor.ATTR_USERNAME, ""));
        String role = String.valueOf(
                rawSession.getAttributes().getOrDefault(TelemetryHandshakeInterceptor.ATTR_ROLE, ""));
        WebSocketSession decorated = new ConcurrentWebSocketSessionDecorator(
                rawSession, SEND_TIME_LIMIT_MS, BUFFER_SIZE_LIMIT_BYTES);
        Connection connection = new Connection(decorated, sessionHash, userIdNumber.longValue(), username, role);
        synchronized (lock) {
            connections.put(decorated.getId(), connection);
        }

        // PENDING: no frames, no broadcast. Re-check DB state after registering
        // so a concurrent revocation cannot miss this connection.
        TelemetryAccess access;
        try {
            access = sessionService.checkTelemetryAccess(sessionHash, now());
        } catch (RuntimeException exception) {
            log.error("WebSocket registration session recheck failed", exception);
            closeConnection(connection, INTERNAL_ERROR);
            return;
        }
        if (access == TelemetryAccess.INVALID) {
            closeConnection(connection, SESSION_INVALID);
            return;
        }
        if (access == TelemetryAccess.NO_PERMISSION) {
            closeConnection(connection, PERMISSION_INVALID);
            return;
        }

        Object snapshot;
        try {
            snapshot = telemetryQueryService.latest();
        } catch (RuntimeException exception) {
            log.error("Failed to load telemetry snapshot for WebSocket session", exception);
            closeConnection(connection, INTERNAL_ERROR);
            return;
        }
        synchronized (lock) {
            if (connection.state != State.PENDING || connections.get(decorated.getId()) != connection) {
                return;
            }
            connection.state = State.ACTIVE;
            try {
                send(connection, "snapshot", snapshot);
            } catch (RuntimeException exception) {
                log.warn("Failed to send telemetry snapshot to session {}: {}",
                        rawSession.getId(), exception.getMessage());
                closeLocked(connection, CloseStatus.SESSION_NOT_RELIABLE);
            }
        }
    }

    public void remove(String sessionId) {
        synchronized (lock) {
            Connection connection = connections.remove(sessionId);
            if (connection == null) {
                return;
            }
            connection.state = State.CLOSED;
        }
    }

    public void publishTelemetry(TelemetryItemResponse item) {
        broadcast("telemetry", item);
    }

    public void publishAlarm(TelemetryAlarmPushResponse event) {
        broadcast("alarm", event);
    }

    public int sessionCount() {
        synchronized (lock) {
            return (int) connections.values().stream().filter(connection -> connection.state == State.ACTIVE).count();
        }
    }

    public int pendingCount() {
        synchronized (lock) {
            return (int) connections.values().stream().filter(connection -> connection.state == State.PENDING).count();
        }
    }

    @EventListener
    public void onSessionRevoked(SessionRevokedEvent event) {
        closeSessions(event.sessionHashes(), SESSION_INVALID);
    }

    @Scheduled(fixedDelay = 60_000L, initialDelay = 60_000L)
    public void scheduledRecheck() {
        try {
            recheckSessions();
        } catch (RuntimeException exception) {
            log.error("Scheduled WebSocket session recheck failed", exception);
        }
    }

    /** Re-checks each distinct session hash currently present and closes on failure. */
    public void recheckSessions() {
        Set<String> hashes = new LinkedHashSet<>();
        synchronized (lock) {
            for (Connection connection : connections.values()) {
                if (connection.state == State.ACTIVE || connection.state == State.PENDING) {
                    hashes.add(connection.sessionHash);
                }
            }
        }
        for (String hash : hashes) {
            TelemetryAccess access;
            try {
                access = sessionService.checkTelemetryAccess(hash, now());
            } catch (RuntimeException exception) {
                log.error("WebSocket session recheck failed due to database error", exception);
                closeBySessionHash(hash, INTERNAL_ERROR);
                continue;
            }
            if (access == TelemetryAccess.INVALID) {
                closeBySessionHash(hash, SESSION_INVALID);
            } else if (access == TelemetryAccess.NO_PERMISSION) {
                closeBySessionHash(hash, PERMISSION_INVALID);
            }
        }
    }

    private void closeSessions(List<String> hashes, CloseStatus status) {
        for (String hash : hashes) {
            closeBySessionHash(hash, status);
        }
    }

    private void closeBySessionHash(String sessionHash, CloseStatus status) {
        synchronized (lock) {
            List<Connection> toClose = new ArrayList<>();
            for (Connection connection : connections.values()) {
                if (connection.sessionHash.equals(sessionHash)) {
                    connection.state = State.CLOSED;
                    connections.remove(connection.session.getId());
                    toClose.add(connection);
                }
            }
            for (Connection connection : toClose) {
                closeSessionQuietly(connection.session, status);
            }
        }
    }

    private void closeConnection(Connection connection, CloseStatus status) {
        synchronized (lock) {
            closeLocked(connection, status);
        }
    }

    private void closeLocked(Connection connection, CloseStatus status) {
        connection.state = State.CLOSED;
        connections.remove(connection.session.getId());
        closeSessionQuietly(connection.session, status);
    }

    private static void closeSessionQuietly(WebSocketSession session, CloseStatus status) {
        if (session.isOpen()) {
            try {
                session.close(status);
            } catch (IOException exception) {
                log.debug("Failed to close telemetry session {}: {}", session.getId(), exception.getMessage());
            }
        }
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        if (session.isOpen()) {
            try {
                session.close(status);
            } catch (IOException exception) {
                log.debug("Failed to close telemetry session {}: {}", session.getId(), exception.getMessage());
            }
        }
    }

    private void broadcast(String type, Object data) {
        String payload;
        try {
            payload = jsonMapper.writeValueAsString(
                    new SocketFrame(type, clock.instant().truncatedTo(ChronoUnit.MILLIS), data));
        } catch (RuntimeException exception) {
            log.error("Failed to serialize telemetry WebSocket frame type={}", type, exception);
            return;
        }
        synchronized (lock) {
            for (Connection connection : new ArrayList<>(connections.values())) {
                if (connection.state != State.ACTIVE) {
                    continue;
                }
                WebSocketSession session = connection.session;
                if (!session.isOpen()) {
                    closeLocked(connection, CloseStatus.NORMAL);
                    continue;
                }
                try {
                    session.sendMessage(new TextMessage(payload));
                } catch (IOException | RuntimeException exception) {
                    log.debug("Dropping telemetry session {} after send failure: {}",
                            session.getId(), exception.getMessage());
                    closeLocked(connection, CloseStatus.SESSION_NOT_RELIABLE);
                }
            }
        }
    }

    private void send(Connection connection, String type, Object data) {
        try {
            String payload = jsonMapper.writeValueAsString(
                    new SocketFrame(type, clock.instant().truncatedTo(ChronoUnit.MILLIS), data));
            connection.session.sendMessage(new TextMessage(payload));
        } catch (IOException exception) {
            throw new IllegalStateException("WebSocket send failed", exception);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    public record SocketFrame(String type, Instant sent_at, Object data) {
    }
}