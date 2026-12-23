package com.equipops.telemetry.ws;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class TelemetryWebSocketConfig implements WebSocketConfigurer {

    private final TelemetryWebSocketHandler handler;
    private final TelemetryHandshakeInterceptor handshakeInterceptor;

    public TelemetryWebSocketConfig(TelemetryWebSocketHandler handler,
                                    TelemetryHandshakeInterceptor handshakeInterceptor) {
        this.handler = handler;
        this.handshakeInterceptor = handshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/telemetry")
                .addInterceptors(handshakeInterceptor)
                .setAllowedOriginPatterns("*");
    }
}