package com.equipops.testsupport;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import com.equipops.identity.TechnicianSummary;
import com.equipops.identity.UserAccount;
import com.equipops.identity.UserRepository;
import com.equipops.shared.security.Role;

public class InMemoryUserRepository implements UserRepository {

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final AtomicLong ids = new AtomicLong(1);
    private final Map<Long, UserAccount> byId = new HashMap<>();
    private final Map<String, Long> idByUsername = new HashMap<>();
    private final Map<Long, Instant> lastLoginAtById = new HashMap<>();

    public synchronized long addUser(String username, String displayName, String password,
                                     Role role, String workshop, boolean enabled) {
        long id = ids.getAndIncrement();
        UserAccount account = new UserAccount(
                id, username, encoder.encode(password), displayName, role, workshop, enabled, 0, null);
        byId.put(id, account);
        idByUsername.put(username, id);
        return id;
    }

    public synchronized void clear() {
        ids.set(1);
        byId.clear();
        idByUsername.clear();
        lastLoginAtById.clear();
    }

    /** Test helper to model account administration after a token was issued. */
    public synchronized void replaceAccount(long userId, Role role, String workshop, boolean enabled) {
        UserAccount current = byId.get(userId);
        if (current == null) {
            throw new IllegalArgumentException("unknown user " + userId);
        }
        byId.put(userId, new UserAccount(
                current.id(), current.username(), current.passwordHash(), current.displayName(),
                role, workshop, enabled, current.failedLoginCount(), current.lockedUntil()));
    }

    /** Test helper to model a deleted account while old tokens may still exist. */
    public synchronized void removeUser(long userId) {
        UserAccount removed = byId.remove(userId);
        if (removed != null) {
            idByUsername.remove(removed.username());
            lastLoginAtById.remove(userId);
        }
    }

    public synchronized Optional<Instant> lastLoginAt(long userId) {
        return Optional.ofNullable(lastLoginAtById.get(userId));
    }

    @Override
    public synchronized Optional<UserAccount> findByUsernameForUpdate(String username) {
        Long id = idByUsername.get(username);
        return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
    }

    @Override
    public synchronized Optional<UserAccount> findById(long id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public synchronized Optional<UserAccount> findByIdForUpdate(long id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public synchronized void updateAccess(long userId, Role role, String workshop, boolean enabled) {
        UserAccount current = byId.get(userId);
        if (current == null) {
            return;
        }
        byId.put(userId, new UserAccount(
                current.id(), current.username(), current.passwordHash(), current.displayName(),
                role, workshop, enabled, current.failedLoginCount(), current.lockedUntil()));
    }

    @Override
    public synchronized void updatePasswordHash(long userId, String passwordHash) {
        UserAccount current = byId.get(userId);
        if (current == null) {
            return;
        }
        byId.put(userId, new UserAccount(
                current.id(), current.username(), passwordHash, current.displayName(),
                current.role(), current.workshop(), current.enabled(),
                current.failedLoginCount(), current.lockedUntil()));
    }

    @Override
    public synchronized List<TechnicianSummary> findEnabledTechnicians() {
        return byId.values().stream()
                .filter(account -> account.role() == Role.TECHNICIAN && account.enabled())
                .sorted(Comparator.comparingLong(UserAccount::id))
                .map(account -> new TechnicianSummary(
                        account.id(), account.displayName(), account.workshop(), true))
                .toList();
    }

    @Override
    public synchronized void updateLoginFailure(long userId, int failedLoginCount, Instant lockedUntil) {
        UserAccount current = byId.get(userId);
        if (current == null) {
            return;
        }
        byId.put(userId, new UserAccount(
                current.id(), current.username(), current.passwordHash(), current.displayName(),
                current.role(), current.workshop(), current.enabled(), failedLoginCount, lockedUntil));
    }

    @Override
    public synchronized void updateLoginSuccess(long userId, Instant loginAt) {
        UserAccount current = byId.get(userId);
        if (current == null) {
            return;
        }
        byId.put(userId, new UserAccount(
                current.id(), current.username(), current.passwordHash(), current.displayName(),
                current.role(), current.workshop(), current.enabled(), 0, null));
        lastLoginAtById.put(userId, loginAt);
    }
}
