package com.equipops.identity;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.equipops.shared.security.Role;

public interface UserRepository {

    Optional<UserAccount> findByUsernameForUpdate(String username);

    Optional<UserAccount> findById(long id);

    Optional<UserAccount> findByIdForUpdate(long id);

    void updateAccess(long userId, Role role, String workshop, boolean enabled);

    void updatePasswordHash(long userId, String passwordHash);

    List<TechnicianSummary> findEnabledTechnicians();

    void updateLoginFailure(long userId, int failedLoginCount, Instant lockedUntil);

    void updateLoginSuccess(long userId, Instant loginAt);
}
