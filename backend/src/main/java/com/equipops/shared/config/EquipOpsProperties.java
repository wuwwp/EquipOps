package com.equipops.shared.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed mapping for the environment variables declared in .env.example.
 * Values are placeholders at the skeleton stage; feature tickets add validation.
 */
@ConfigurationProperties(prefix = "equipops")
public record EquipOpsProperties(
        Auth auth,
        Demo demo,
        Agent agent,
        Storage storage,
        Alarm alarm) {

    public record Auth(String jwtSecret, String jwtSecretPrevious) {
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
