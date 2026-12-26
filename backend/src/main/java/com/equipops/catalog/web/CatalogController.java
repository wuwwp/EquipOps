package com.equipops.catalog.web;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.catalog.CatalogService;
import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;

@RestController
@RequestMapping("/api")
public class CatalogController {

    private final CatalogService catalogService;
    private final AuthService authService;

    public CatalogController(CatalogService catalogService, AuthService authService) {
        this.catalogService = catalogService;
        this.authService = authService;
    }

    @GetMapping("/scan/{token}")
    @PreAuthorize("hasAuthority('equipment:scan')")
    public ScanResponse scan(@AuthenticationPrincipal SessionUserPrincipal principal, @PathVariable String token) {
        CurrentUserProfile user = authService.currentUser(principal);
        return ScanResponse.from(catalogService.scan(token, user.role(), user.id(), user.workshop()));
    }

    @GetMapping("/equipment")
    @PreAuthorize("hasAuthority('equipment:read')")
    public EquipmentListResponse listEquipment(
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return EquipmentListResponse.from(catalogService.listEquipment(page, size));
    }

    @GetMapping("/equipment/{id}")
    @PreAuthorize("hasAuthority('equipment:read')")
    public EquipmentResponse getEquipment(@PathVariable long id) {
        return EquipmentResponse.from(catalogService.getEquipment(id));
    }

    @GetMapping("/fault-types")
    @PreAuthorize("hasAuthority('fault_type:read')")
    public FaultTypeListResponse listFaultTypes() {
        return FaultTypeListResponse.from(catalogService.listFaultTypes());
    }
}
