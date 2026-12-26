package com.equipops.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.equipops.shared.security.InMemorySessionRepository;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.SessionSecuritySettings;
import com.equipops.shared.security.SessionService;
import com.equipops.testsupport.InMemoryUserRepository;

class AccountMaintenanceServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    private InMemoryUserRepository users;
    private SessionService sessions;
    private AccountMaintenanceService service;
    private long userId;

    @BeforeEach
    void setUp() {
        users = new InMemoryUserRepository();
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("users", users);
        ObjectProvider<UserRepository> provider = beans.getBeanProvider(UserRepository.class);
        InMemorySessionRepository repository = new InMemorySessionRepository(provider);
        SessionSecuritySettings settings = new SessionSecuritySettings(
                "equipops_session", "XSRF-TOKEN", false,
                Duration.ofMinutes(30), Duration.ofHours(12), Duration.ofSeconds(60),
                Duration.ofDays(7), 500, Duration.ofHours(1), Set.of("http://localhost:5173"));
        sessions = new SessionService(
                repository, settings, Clock.fixed(T0, ZoneOffset.UTC), event -> {
        });
        service = new AccountMaintenanceService(users, sessions);
        userId = users.addUser("maint_op", "维护操作工", "hash-1", Role.OPERATOR, "workshop_1", true);
    }

    @Test
    void sameRoleWorkshopAdjustmentKeepsSessionAndUsesNewScopeOnNextLookup() {
        String raw = sessions.createForLogin(users.findById(userId).orElseThrow(), null);

        AccountMaintenanceService.ChangeResult result =
                service.updateAccess(userId, Role.OPERATOR, "workshop_2", true);

        assertThat(result.sessionsRevoked()).isFalse();
        var principal = sessions.authenticate(raw, true).orElseThrow();
        assertThat(principal.workshop()).isEqualTo("workshop_2");
        assertThat(principal.role()).isEqualTo("operator");
    }

    @Test
    void mixedOrEscalatedRoleConversionRevokesAllSessions() {
        String raw = sessions.createForLogin(users.findById(userId).orElseThrow(), null);

        AccountMaintenanceService.ChangeResult result =
                service.updateAccess(userId, Role.TECHNICIAN, "workshop_2", true);

        assertThat(result.sessionsRevoked()).isTrue();
        assertThat(sessions.authenticate(raw, true)).isEmpty();
    }

    @Test
    void disableAndReenableBothRevokeExistingSessions() {
        String raw = sessions.createForLogin(users.findById(userId).orElseThrow(), null);
        assertThat(service.updateAccess(userId, Role.OPERATOR, "workshop_1", false).sessionsRevoked())
                .isTrue();
        assertThat(sessions.authenticate(raw, true)).isEmpty();

        String second = sessions.createForLogin(users.findById(userId).orElseThrow(), null);
        assertThat(service.updateAccess(userId, Role.OPERATOR, "workshop_1", true).sessionsRevoked())
                .isTrue();
        assertThat(sessions.authenticate(second, true)).isEmpty();
    }

    @Test
    void passwordResetRevokesSessions() {
        String raw = sessions.createForLogin(users.findById(userId).orElseThrow(), null);

        service.resetPassword(userId, "hash-2");

        assertThat(users.findById(userId).orElseThrow().passwordHash()).isEqualTo("hash-2");
        assertThat(sessions.authenticate(raw, true)).isEmpty();
    }

    @Test
    void policyComparesPermissionSetsNotRoleHierarchy() {
        assertThat(AccountSecurityPolicy.requiresSessionRevocation(
                Role.TECHNICIAN, "workshop_1", true,
                Role.OPERATOR, "workshop_1", true)).isTrue();
        assertThat(AccountSecurityPolicy.requiresSessionRevocation(
                Role.OPERATOR, "workshop_1", true,
                Role.OPERATOR, "workshop_2", true)).isFalse();
        UserAccount before = new UserAccount(userId, "u", "h1", "n", Role.OPERATOR,
                "workshop_1", true, 0, null);
        UserAccount renamed = new UserAccount(userId, "u", "h1", "n2", Role.OPERATOR,
                "workshop_1", true, 0, null);
        assertThat(AccountSecurityPolicy.requiresSessionRevocation(before, renamed)).isFalse();
        UserAccount reset = new UserAccount(userId, "u", "h2", "n", Role.OPERATOR,
                "workshop_1", true, 0, null);
        assertThat(AccountSecurityPolicy.requiresSessionRevocation(before, reset)).isTrue();
    }
}