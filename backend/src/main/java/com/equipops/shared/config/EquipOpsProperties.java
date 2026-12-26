package com.equipops.shared.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed mapping for the environment variables declared in .env.example.
 */
@ConfigurationProperties(prefix = "equipops")
public record EquipOpsProperties(
        Auth auth,
        Demo demo,
        Agent agent,
        Storage storage,
        Alarm alarm) {

    public record Auth(Session session, WebSocket websocket) {
    }

    public record Session(
            String cookieName,
            String csrfCookieName,
            boolean secure,
            Duration idleTimeout,
            Duration absoluteTimeout,
            Duration touchThrottle,
            Duration cleanupRetention,
            int cleanupBatchSize,
            Duration cleanupInterval) {
    }

    public record WebSocket(String allowedOrigins) {
    }

    public record Demo(String password) {
    }

    public record Agent(String internalToken, String allowlistFile) {
    }

    public record Storage(String attachmentPath) {
    }

    public record Alarm(String apiKey, String apiKeyPrevious) {
    }
}