package com.equipops.intake;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.equipops.shared.config.EquipOpsProperties;

class AlarmKeyAuthenticatorTest {

    @Test
    void acceptsCurrentAndPreviousKeysAndRejectsMissingOrWrongKeys() {
        AlarmKeyAuthenticator authenticator = new AlarmKeyAuthenticator(properties("current-key", "previous-key"));

        assertThat(authenticator.matches("current-key")).isTrue();
        assertThat(authenticator.matches("previous-key")).isTrue();
        assertThat(authenticator.matches("wrong-key")).isFalse();
        assertThat(authenticator.matches("")).isFalse();
        assertThat(authenticator.matches(null)).isFalse();
        assertThat(authenticator.matches("current-key ")).isFalse();
    }

    @Test
    void rotationRemovesPreviousKeyWhenUnconfigured() {
        AlarmKeyAuthenticator rotated = new AlarmKeyAuthenticator(properties("new-key", null));

        assertThat(rotated.matches("new-key")).isTrue();
        assertThat(rotated.matches("previous-key")).isFalse();
    }

    @Test
    void blankConfiguredKeysLeaveEndpointClosed() {
        AlarmKeyAuthenticator closed = new AlarmKeyAuthenticator(properties("", "   "));

        assertThat(closed.matches("")).isFalse();
        assertThat(closed.matches(null)).isFalse();
        assertThat(closed.matches("anything")).isFalse();
    }

    private static EquipOpsProperties properties(String current, String previous) {
        return new EquipOpsProperties(
                null,
                null,
                null,
                null,
                new EquipOpsProperties.Alarm(current, previous));
    }
}
