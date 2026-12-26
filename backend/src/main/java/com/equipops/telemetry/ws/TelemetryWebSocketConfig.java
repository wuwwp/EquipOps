package com.equipops.telemetry.ws;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

import com.equipops.shared.security.SessionSecuritySettings;

@Configuration
@EnableWebSocket
public class TelemetryWebSocketConfig implements WebSocketConfigurer {

    private final TelemetryWebSocketHandler handler;
    private final TelemetryHandshakeInterceptor handshakeInterceptor;
    private final SessionSecuritySettings settings;

    public TelemetryWebSocketConfig(TelemetryWebSocketHandler handler,
                                    TelemetryHandshakeInterceptor handshakeInterceptor,
                                    SessionSecuritySettings settings) {
        this.handler = handler;
        this.handshakeInterceptor = handshakeInterceptor;
        this.settings = settings;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/telemetry")
                .addInterceptors(handshakeInterceptor)
                .setAllowedOriginPatterns(settings.allowedOrigins().toArray(String[]::new));
    }
}