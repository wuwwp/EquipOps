package com.equipops.telemetry.ws;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * One-way live telemetry and alarm feed. Connection setup delegates the
 * PENDING -> ACTIVE registration to the hub, which sends the initial snapshot
 * only after a session recheck.
 */
@Component
public class TelemetryWebSocketHandler extends TextWebSocketHandler {

    private final TelemetryWebSocketHub hub;

    public TelemetryWebSocketHandler(TelemetryWebSocketHub hub) {
        this.hub = hub;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        hub.register(session);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        // Client-to-server messages are intentionally ignored (read-only feed).
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        hub.remove(session.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        hub.remove(session.getId());
    }
}