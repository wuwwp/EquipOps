package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.equipops.identity.UserRepository;
import com.equipops.inventory.InventoryRepository;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import com.equipops.shared.web.ApiException;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.workorder.query.WorkOrderQueryRepository;

class SessionIdempotentReplayGuardTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    private InMemoryUserRepository users;
    private SessionService sessions;
    private WorkOrderQueryRepository workOrders;
    private InventoryRepository inventory;
    private SessionIdempotentReplayGuard guard;
    private long userId;
    private String rawSession;
    private WorkOrderQueryRepository.WorkOrderAccessRow row;

    @BeforeEach
    void setUp() {
        users = new InMemoryUserRepository();
        userId = users.addUser("guard_op", "范围测试操作工", "hash", Role.OPERATOR, "workshop_1", true);
        workOrders = mock(WorkOrderQueryRepository.class);
        inventory = mock(InventoryRepository.class);
        row = mock(WorkOrderQueryRepository.WorkOrderAccessRow.class);
        when(row.id()).thenReturn(42L);
        when(row.workshop()).thenReturn("workshop_1");
        when(row.reporterId()).thenReturn(999L);
        when(row.assignedTo()).thenReturn(888L);
        when(workOrders.findWorkOrderAccessById(42L)).thenReturn(Optional.of(row));

        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("users", users);
        beans.addBean("workOrders", workOrders);
        beans.addBean("inventory", inventory);
        ObjectProvider<UserRepository> userProvider = beans.getBeanProvider(UserRepository.class);
        ObjectProvider<WorkOrderQueryRepository> workOrderProvider =
                beans.getBeanProvider(WorkOrderQueryRepository.class);
        ObjectProvider<InventoryRepository> inventoryProvider =
                beans.getBeanProvider(InventoryRepository.class);
        InMemorySessionRepository repository = new InMemorySessionRepository(userProvider);
        SessionSecuritySettings settings = new SessionSecuritySettings(
                "equipops_session", "XSRF-TOKEN", false,
                Duration.ofMinutes(30), Duration.ofHours(12), Duration.ofSeconds(60),
                Duration.ofDays(7), 500, Duration.ofHours(1), Set.of("http://localhost:5173"));
        sessions = new SessionService(repository, settings, Clock.fixed(T0, ZoneOffset.UTC), event -> {
        });
        rawSession = sessions.createForLogin(users.findById(userId).orElseThrow(), null);
        guard = new SessionIdempotentReplayGuard(sessions, workOrderProvider, inventoryProvider);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void allowsReplayWhenActorSessionAndWorkOrderScopeStillMatch() {
        authenticateCurrentSession();

        assertThatCode(() -> guard.check(request(userId, "/api/work-orders/42/accept"), record()))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsReplayWhenActorDoesNotMatchAuthenticatedUser() {
        authenticateCurrentSession();

        assertThatThrownBy(() -> guard.check(request(userId + 1, "/api/work-orders/42/accept"), record()))
                .isInstanceOfSatisfying(ApiException.class, error -> {
                    assertThat(error.code()).isEqualTo("FORBIDDEN");
                    assertThat(error.details()).containsEntry("reason", "ACTOR_MISMATCH");
                });
    }

    @Test
    void rejectsReplayAfterWorkshopChangeRemovesWorkOrderScope() {
        changeWorkshopToWorkshop2();
        authenticateCurrentSession();

        assertThatThrownBy(() -> guard.check(request(userId, "/api/work-orders/42/safety-confirmations"), record()))
                .isInstanceOfSatisfying(ApiException.class, error -> {
                    assertThat(error.status().value()).isEqualTo(404);
                    assertThat(error.code()).isEqualTo("NOT_FOUND");
                    assertThat(error.denialReason()).isEqualTo(AuthzDenialReason.OUT_OF_SCOPE);
                });
    }

    @Test
    void reservationReplayResolvesOwningWorkOrderBeforeAllowingResponse() {
        authenticateCurrentSession();
        var reservation = mock(InventoryRepository.ReservationRecord.class);
        when(reservation.workOrderId()).thenReturn(42L);
        when(inventory.findReservationById(7L)).thenReturn(Optional.of(reservation));

        guard.check(request(userId, "/api/reservations/7/issue"), record());

        changeWorkshopToWorkshop2();
        authenticateCurrentSession();
        assertThatThrownBy(() -> guard.check(request(userId, "/api/reservations/7/issue"), record()))
                .isInstanceOfSatisfying(ApiException.class, error -> {
                    assertThat(error.code()).isEqualTo("NOT_FOUND");
                    assertThat(error.denialReason()).isEqualTo(AuthzDenialReason.OUT_OF_SCOPE);
                });
    }

    @Test
    void directServiceExecutionWithoutSecurityContextKeepsExistingUnitTestBehavior() {
        assertThatCode(() -> guard.check(request(userId, "/api/work-orders/42/accept"), record()))
                .doesNotThrowAnyException();
    }

    private void authenticateCurrentSession() {
        SessionUserPrincipal principal = sessions.authenticate(rawSession, true).orElseThrow();
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
    }

    private void changeWorkshopToWorkshop2() {
        new com.equipops.identity.AccountMaintenanceService(users, sessions)
                .updateAccess(userId, Role.OPERATOR, "workshop_2", true);
    }

    private static IdempotencyRequest request(long actorId, String path) {
        return new IdempotencyRequest(actorId, "POST " + path, "key-guard-0001", "POST", path, "", null);
    }

    private static IdempotencyRecord record() {
        return new IdempotencyRecord(1L, 1L, "endpoint", "key-guard-0001", "hash", "completed",
                "owner", T0, 200, "{}", 42L, T0, T0, T0.plusSeconds(3600));
    }
}