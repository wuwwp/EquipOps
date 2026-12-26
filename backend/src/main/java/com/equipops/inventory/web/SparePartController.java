package com.equipops.inventory.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.inventory.InventoryActor;
import com.equipops.inventory.InventoryService;
import com.equipops.inventory.InventoryService.PendingReturnPage;
import com.equipops.inventory.InventoryService.ReceiveResult;
import com.equipops.inventory.InventoryService.SparePartPage;
import com.equipops.inventory.InventoryService.StockMovementPage;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.web.IdempotentResponses;
import com.equipops.shared.web.StrictRequestBody;

@RestController
@RequestMapping("/api/spare-parts")
public class SparePartController {

    static final String RECEIVE_ENDPOINT = "POST /api/spare-parts/{id}/receive";

    private final InventoryService inventoryService;
    private final AuthService authService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;

    public SparePartController(InventoryService inventoryService,
                               AuthService authService,
                               IdempotentCommandExecutor idempotentCommandExecutor) {
        this.inventoryService = inventoryService;
        this.authService = authService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('spare_part:read')")
    public Object listSpareParts(
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal SessionUserPrincipal principal) {
        CurrentUserProfile user = authService.currentUser(principal);
        InventoryActor actor = new InventoryActor(user.id(), user.role(), user.workshop());
        SparePartPage result = inventoryService.listSpareParts(actor, page, size);
        if ("technician".equals(user.role())) {
            return SparePartCatalogListResponse.from(result);
        }
        return SparePartFullListResponse.from(result);
    }

    @GetMapping("/return-tasks")
    @PreAuthorize("hasAuthority('spare_part:return_task:read')")
    public ReturnTaskListResponse listReturnTasks(
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal SessionUserPrincipal principal) {
        CurrentUserProfile user = authService.currentUser(principal);
        InventoryActor actor = new InventoryActor(user.id(), user.role(), user.workshop());
        PendingReturnPage result = inventoryService.listPendingReturns(actor, page, size);
        return ReturnTaskListResponse.from(result);
    }

    @GetMapping("/{id}/movements")
    @PreAuthorize("hasAuthority('spare_part:movement:read')")
    public StockMovementListResponse listMovements(
            @PathVariable("id") long partId,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal SessionUserPrincipal principal) {
        CurrentUserProfile user = authService.currentUser(principal);
        InventoryActor actor = new InventoryActor(user.id(), user.role(), user.workshop());
        StockMovementPage result = inventoryService.listMovements(partId, actor, page, size);
        return StockMovementListResponse.from(result);
    }

    @PostMapping("/{id}/receive")
    @PreAuthorize("hasAuthority('spare_part:receive')")
    public ResponseEntity<StockMutationResponse> receive(
            @PathVariable("id") long partId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal SessionUserPrincipal principal,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(principal);
        InventoryActor actor = new InventoryActor(user.id(), user.role(), user.workshop());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        inventoryService.validateReceiveRequest(partId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), RECEIVE_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        IdempotencyResult<StockMutationResponse> result = idempotentCommandExecutor.execute(
                request,
                StockMutationResponse.class,
                context -> {
                    ReceiveResult outcome = inventoryService.receive(partId, rawBody, actor, ip);
                    return new CommandResult<>(200, StockMutationResponse.from(outcome));
                });
        return IdempotentResponses.toResponse(result);
    }
}
