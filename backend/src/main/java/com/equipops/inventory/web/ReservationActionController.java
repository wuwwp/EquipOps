package com.equipops.inventory.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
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
import com.equipops.inventory.InventoryService.ReservationMutationResult;
import com.equipops.inventory.ReservationSnapshotHolder;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.web.StrictRequestBody;

@RestController
@RequestMapping("/api/reservations")
public class ReservationActionController {

    static final String ISSUE_ENDPOINT = "POST /api/reservations/{id}/issue";
    static final String RETURN_ENDPOINT = "POST /api/reservations/{id}/return";
    static final String RELEASE_ENDPOINT = "POST /api/reservations/{id}/release";

    private final InventoryService inventoryService;
    private final AuthService authService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;

    public ReservationActionController(InventoryService inventoryService,
                                       AuthService authService,
                                       IdempotentCommandExecutor idempotentCommandExecutor) {
        this.inventoryService = inventoryService;
        this.authService = authService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
    }

    @PostMapping("/{id}/issue")
    @PreAuthorize("hasRole('STOREKEEPER')")
    public ResponseEntity<ReservationMutationResponse> issue(
            @PathVariable("id") long reservationId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        InventoryActor actor = new InventoryActor(user.id(), user.role(), user.workshop());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        inventoryService.validateQuantityRequest(reservationId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), ISSUE_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        ReservationSnapshotHolder snapshotHolder = new ReservationSnapshotHolder();
        inventoryService.captureReservationSnapshot(reservationId, snapshotHolder);
        IdempotencyResult<ReservationMutationResponse> result = idempotentCommandExecutor.execute(
                request,
                ReservationMutationResponse.class,
                context -> {
                    ReservationMutationResult outcome =
                            inventoryService.issue(reservationId, rawBody, actor, ip, snapshotHolder);
                    return new CommandResult<>(200, ReservationMutationResponse.from(outcome));
                });
        return respond(result);
    }

    @PostMapping("/{id}/return")
    @PreAuthorize("hasRole('STOREKEEPER')")
    public ResponseEntity<ReservationMutationResponse> returnReservation(
            @PathVariable("id") long reservationId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        InventoryActor actor = new InventoryActor(user.id(), user.role(), user.workshop());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        inventoryService.validateQuantityRequest(reservationId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), RETURN_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        ReservationSnapshotHolder snapshotHolder = new ReservationSnapshotHolder();
        inventoryService.captureReservationSnapshot(reservationId, snapshotHolder);
        IdempotencyResult<ReservationMutationResponse> result = idempotentCommandExecutor.execute(
                request,
                ReservationMutationResponse.class,
                context -> {
                    ReservationMutationResult outcome =
                            inventoryService.returnStock(reservationId, rawBody, actor, ip, snapshotHolder);
                    return new CommandResult<>(200, ReservationMutationResponse.from(outcome));
                });
        return respond(result);
    }

    @PostMapping("/{id}/release")
    @PreAuthorize("hasRole('SUPERVISOR')")
    public ResponseEntity<ReservationMutationResponse> release(
            @PathVariable("id") long reservationId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        InventoryActor actor = new InventoryActor(user.id(), user.role(), user.workshop());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        inventoryService.validateReleaseRequest(reservationId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), RELEASE_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), null);
        ReservationSnapshotHolder snapshotHolder = new ReservationSnapshotHolder();
        inventoryService.captureReservationSnapshot(reservationId, snapshotHolder);
        IdempotencyResult<ReservationMutationResponse> result = idempotentCommandExecutor.execute(
                request,
                ReservationMutationResponse.class,
                context -> {
                    ReservationMutationResult outcome =
                            inventoryService.release(reservationId, actor, ip, snapshotHolder);
                    return new CommandResult<>(200, ReservationMutationResponse.from(outcome));
                });
        return respond(result);
    }

    private static ResponseEntity<ReservationMutationResponse> respond(
            IdempotencyResult<ReservationMutationResponse> result) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status());
        result.headers().forEach(builder::header);
        return builder.body(result.body());
    }
}
