package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import com.equipops.shared.config.EquipOpsProperties;
import com.equipops.shared.config.EquipOpsProperties.Auth;
import com.equipops.shared.config.EquipOpsProperties.Session;
import com.equipops.shared.config.EquipOpsProperties.WebSocket;

class SessionSecuritySettingsTest {

    @Test
    void productionDefaultsRequireHostCookiesSecureAndExplicitOrigins() {
        SessionSecuritySettings settings = SessionSecuritySettings.from(
                properties(null, null, null, "https://equipops.example.com/"),
                new MockEnvironment());

        assertThat(settings.cookieName()).isEqualTo("__Host-equipops_session");
        assertThat(settings.csrfCookieName()).isEqualTo("__Host-XSRF-TOKEN");
        assertThat(settings.secure()).isTrue();
        assertThat(settings.idleTimeout()).isEqualTo(Duration.ofMinutes(30));
        assertThat(settings.absoluteTimeout()).isEqualTo(Duration.ofHours(12));
        assertThat(settings.allowedOrigins()).containsExactly("https://equipops.example.com");
    }

    @Test
    void productionRejectsMissingOriginsWildcardsInsecureCookiesAndNonHostNames() {
        MockEnvironment prod = new MockEnvironment();
        assertThatThrownBy(() -> SessionSecuritySettings.from(
                properties(null, null, null, ""), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("origins");
        assertThatThrownBy(() -> SessionSecuritySettings.from(
                properties(null, null, null, "https://*.example.com"), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Wildcard");
        assertThatThrownBy(() -> SessionSecuritySettings.from(
                properties("__Host-equipops_session", "__Host-XSRF-TOKEN", false,
                        "https://equipops.example.com"), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Secure");
        assertThatThrownBy(() -> SessionSecuritySettings.from(
                properties("equipops_session", "__Host-XSRF-TOKEN", true,
                        "https://equipops.example.com"), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("__Host-");
        assertThatThrownBy(() -> SessionSecuritySettings.from(
                properties(null, null, null, "equipops.example.com"), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("scheme://host");
    }

    @Test
    void explicitDemoProfileUsesNonHostCookiesAndAllowsInsecureDemoCookies() {
        MockEnvironment demo = new MockEnvironment();
        demo.setActiveProfiles("demo");
        SessionSecuritySettings settings = SessionSecuritySettings.from(
                properties("", "", false, "http://localhost:5173"), demo);

        assertThat(settings.cookieName()).isEqualTo("equipops_session");
        assertThat(settings.csrfCookieName()).isEqualTo("XSRF-TOKEN");
        assertThat(settings.secure()).isFalse();
        assertThat(settings.allowedOrigins()).containsExactly("http://localhost:5173");
    }

    @Test
    void developmentProfileAlsoAllowsDemoCookies() {
        MockEnvironment dev = new MockEnvironment();
        dev.setActiveProfiles("dev");
        SessionSecuritySettings settings = SessionSecuritySettings.from(
                properties(null, null, null, "http://localhost:*"), dev);

        assertThat(settings.cookieName()).isEqualTo("equipops_session");
        assertThat(settings.csrfCookieName()).isEqualTo("XSRF-TOKEN");
        assertThat(settings.secure()).isTrue();
        assertThat(settings.allowedOrigins()).containsExactly("http://localhost:*");
    }

    @Test
    void validatesTimeoutsCookieNamesAndCleanupSettings() {
        MockEnvironment prod = new MockEnvironment();
        assertThatThrownBy(() -> SessionSecuritySettings.from(
                new EquipOpsProperties(
                        new Auth(new Session("__Host-equipops_session", "__Host-XSRF-TOKEN", true,
                                Duration.ofHours(13), Duration.ofHours(12), Duration.ofSeconds(60),
                                Duration.ofDays(7), 500, Duration.ofHours(1)),
                                new WebSocket("https://equipops.example.com")),
                        null, null, null, null), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("idle/absolute");
        assertThatThrownBy(() -> SessionSecuritySettings.from(
                new EquipOpsProperties(
                        new Auth(new Session("__Host-bad name", "__Host-XSRF-TOKEN", true,
                                Duration.ofMinutes(30), Duration.ofHours(12), Duration.ofSeconds(60),
                                Duration.ofDays(7), 500, Duration.ofHours(1)),
                                new WebSocket("https://equipops.example.com")),
                        null, null, null, null), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cookie name");
        assertThatThrownBy(() -> SessionSecuritySettings.from(
                new EquipOpsProperties(
                        new Auth(new Session("__Host-same", "__Host-same", true,
                                Duration.ofMinutes(30), Duration.ofHours(12), Duration.ofSeconds(60),
                                Duration.ofDays(7), 500, Duration.ofHours(1)),
                                new WebSocket("https://equipops.example.com")),
                        null, null, null, null), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("differ");
        assertThatThrownBy(() -> SessionSecuritySettings.from(
                new EquipOpsProperties(
                        new Auth(new Session("__Host-equipops_session", "__Host-XSRF-TOKEN", true,
                                Duration.ofMinutes(30), Duration.ofHours(12), Duration.ofSeconds(60),
                                Duration.ofDays(7), 500, Duration.ZERO),
                                new WebSocket("https://equipops.example.com")),
                        null, null, null, null), prod))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cleanup");
    }

    @Test
    void parsesTrimmedOriginsAndRejectsOriginWithoutScheme() {
        MockEnvironment demo = new MockEnvironment();
        demo.setActiveProfiles("demo");
        SessionSecuritySettings settings = SessionSecuritySettings.from(
                properties("", "", false, " http://localhost:5173 , https://demo.example.com/ "), demo);
        assertThat(settings.allowedOrigins())
                .containsExactlyInAnyOrder("http://localhost:5173", "https://demo.example.com");
    }

    private static EquipOpsProperties properties(String cookieName, String csrfCookieName,
                                                 Boolean secure, String origins) {
        return new EquipOpsProperties(
                new Auth(new Session(cookieName, csrfCookieName, secure == null || secure,
                        null, null, null, null, 0, null), new WebSocket(origins)),
                null, null, null, null);
    }
}