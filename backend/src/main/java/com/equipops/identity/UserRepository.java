package com.equipops.identity;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface UserRepository {

    Optional<UserAccount> findByUsernameForUpdate(String username);

    Optional<UserAccount> findById(long id);

    List<TechnicianSummary> findEnabledTechnicians();

    void updateLoginFailure(long userId, int failedLoginCount, Instant lockedUntil);

    void updateLoginSuccess(long userId, Instant loginAt);
}
