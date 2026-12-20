package com.equipops.inventory.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.inventory.InventoryActor;
import com.equipops.inventory.InventoryService;
import com.equipops.inventory.InventoryService.ReservationView;
import com.equipops.inventory.InventoryService.ReserveResult;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.web.StrictRequestBody;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderActionService;
import com.equipops.workorder.WorkOrderActor;

@RestController
@RequestMapping("/api/work-orders")
public class ReservationController {

    static final String CREATE_ENDPOINT = "POST /api/work-orders/{id}/reservations";

    private final InventoryService inventoryService;
    private final AuthService authService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;
    private final WorkOrderActionService workOrderActionService;

    public ReservationController(InventoryService inventoryService,
                                 AuthService authService,
                                 IdempotentCommandExecutor idempotentCommandExecutor,
                                 WorkOrderActionService workOrderActionService) {
        this.inventoryService = inventoryService;
        this.authService = authService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
        this.workOrderActionService = workOrderActionService;
    }

    @PostMapping("/{id}/reservations")
    @PreAuthorize("hasRole('TECHNICIAN')")
    public ResponseEntity<ReservationTechnicianResponse> createReservation(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        InventoryActor actor = new InventoryActor(user.id(), user.role(), user.workshop());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        inventoryService.validateReservationRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), CREATE_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        try {
            IdempotencyResult<ReservationTechnicianResponse> result = idempotentCommandExecutor.execute(
                    request,
                    ReservationTechnicianResponse.class,
                    context -> {
                        ReserveResult outcome = inventoryService.reserve(workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(201,
                                ReservationTechnicianResponse.from(outcome.reservation()));
                    });
            ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status());
            result.headers().forEach(builder::header);
            return builder.body(result.body());
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(
                    exception, new WorkOrderActor(actor.userId(), actor.role()), ip);
            throw exception;
        }
    }

    @GetMapping("/{id}/reservations")
    @PreAuthorize("hasAnyRole('OPERATOR', 'TECHNICIAN', 'SUPERVISOR', 'STOREKEEPER')")
    public Object listReservations(
            @PathVariable("id") long workOrderId,
            @AuthenticationPrincipal Jwt jwt) {
        CurrentUserProfile user = authService.currentUser(jwt);
        InventoryActor actor = new InventoryActor(user.id(), user.role(), user.workshop());
        ReservationView view = inventoryService.reservationView(workOrderId, actor);
        return switch (user.role()) {
            case "operator" -> ReservationListSummaryResponse.from(view);
            case "technician" -> ReservationListTechnicianResponse.from(view);
            default -> ReservationListFullResponse.from(view);
        };
    }
}
