package com.equipops.identity;

import java.time.Instant;

import com.equipops.shared.security.Role;

public record UserAccount(
        long id,
        String username,
        String passwordHash,
        String displayName,
        Role role,
        String workshop,
        boolean enabled,
        int failedLoginCount,
        Instant lockedUntil) {

    public boolean isLockedAt(Instant now) {
        return lockedUntil != null && now.isBefore(lockedUntil);
    }
}
