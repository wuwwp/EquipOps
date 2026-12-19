package com.equipops.identity;

import java.time.Instant;
import java.util.Optional;

public interface UserRepository {

    Optional<UserAccount> findByUsernameForUpdate(String username);

    Optional<UserAccount> findById(long id);

    void updateLoginFailure(long userId, int failedLoginCount, Instant lockedUntil);

    void updateLoginSuccess(long userId, Instant loginAt);
}
