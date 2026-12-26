package com.equipops.shared.security;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import com.equipops.inventory.InventoryRepository;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import com.equipops.shared.idempotency.IdempotentReplayGuard;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.web.ApiException;
import com.equipops.workorder.query.WorkOrderQueryRepository;

/**
 * Production replay guard: before returning a stored idempotent response, the
 * request must still belong to the authenticated session user and the target
 * work order/reservation must remain inside that user's current work-order
 * scope. Method security has already re-checked the current permission; this
 * guard closes the data-scope gap after a workshop/role change.
 */
@Component
public class SessionIdempotentReplayGuard implements IdempotentReplayGuard {

    private static final Pattern WORK_ORDER_PATH =
            Pattern.compile("^.*/api/work-orders/([0-9]+)(?:/.*)?$");
    private static final Pattern RESERVATION_PATH =
            Pattern.compile("^.*/api/reservations/([0-9]+)(?:/.*)?$");

    private final SessionService sessionService;
    private final ObjectProvider<WorkOrderQueryRepository> workOrderQueryRepositories;
    private final ObjectProvider<InventoryRepository> inventoryRepositories;

    public SessionIdempotentReplayGuard(
            SessionService sessionService,
            ObjectProvider<WorkOrderQueryRepository> workOrderQueryRepositories,
            ObjectProvider<InventoryRepository> inventoryRepositories) {
        this.sessionService = sessionService;
        this.workOrderQueryRepositories = workOrderQueryRepositories;
        this.inventoryRepositories = inventoryRepositories;
    }

    @Override
    public void check(IdempotencyRequest request, IdempotencyRecord record) {
        Optional<SessionUserPrincipal> current = currentPrincipal();
        if (current.isEmpty()) {
            // Direct service/unit-test execution outside an HTTP security context.
            return;
        }
        SessionUserPrincipal principal = current.get();
        if (principal.userId() != request.actorId()) {
            throw ApiException.forbiddenWithReason("ACTOR_MISMATCH", "当前登录用户与请求身份不一致");
        }
        if (!sessionService.isSessionActive(principal.sessionHash(), sessionService.now())) {
            throw ApiException.unauthorized("登录状态无效，请重新登录");
        }
        Long workOrderId = resolveWorkOrderId(request.path());
        if (workOrderId == null) {
            return;
        }
        requireWorkOrderVisible(principal, workOrderId);
    }

    private Optional<SessionUserPrincipal> currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof SessionUserPrincipal principal)) {
            return Optional.empty();
        }
        return Optional.of(principal);
    }

    private Long resolveWorkOrderId(String path) {
        if (path == null) {
            return null;
        }
        Matcher workOrder = WORK_ORDER_PATH.matcher(path);
        if (workOrder.matches()) {
            return Long.parseLong(workOrder.group(1));
        }
        Matcher reservation = RESERVATION_PATH.matcher(path);
        if (reservation.matches()) {
            long reservationId = Long.parseLong(reservation.group(1));
            InventoryRepository inventory = inventoryRepositories.getIfAvailable();
            if (inventory == null) {
                return null;
            }
            return inventory.findReservationById(reservationId)
                    .map(InventoryRepository.ReservationRecord::workOrderId)
                    .orElse(null);
        }
        return null;
    }

    private void requireWorkOrderVisible(SessionUserPrincipal principal, long workOrderId) {
        WorkOrderQueryRepository repository = workOrderQueryRepositories.getIfAvailable();
        Role role = Role.fromClaim(principal.role()).orElse(null);
        if (repository == null || role == null) {
            throw ApiException.outOfScope("工单不存在");
        }
        WorkOrderQueryRepository.WorkOrderAccessRow row =
                repository.findWorkOrderAccessById(workOrderId).orElse(null);
        if (row == null) {
            throw ApiException.notFound("工单不存在");
        }
        WorkOrderScope scope = WorkOrderAccessPolicy.scopeFor(role, principal.userId(), principal.workshop());
        boolean hasSparePartLink = scope.kind() == WorkOrderScope.Kind.SPARE_PART_LINKED
                && repository.hasSparePartLink(row.id());
        if (!WorkOrderAccessPolicy.canView(scope, row.workshop(), row.reporterId(),
                row.assignedTo(), hasSparePartLink)) {
            throw ApiException.outOfScope("工单不存在");
        }
    }
}