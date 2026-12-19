package com.equipops.catalog.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.catalog.CatalogService;

@RestController
@RequestMapping("/api")
public class CatalogController {

    private final CatalogService catalogService;

    public CatalogController(CatalogService catalogService) {
        this.catalogService = catalogService;
    }

    @GetMapping("/scan/{token}")
    public ScanResponse scan(@PathVariable String token) {
        return ScanResponse.from(catalogService.scan(token));
    }

    @GetMapping("/equipment")
    public EquipmentListResponse listEquipment(
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return EquipmentListResponse.from(catalogService.listEquipment(page, size));
    }

    @GetMapping("/equipment/{id}")
    public EquipmentResponse getEquipment(@PathVariable long id) {
        return EquipmentResponse.from(catalogService.getEquipment(id));
    }

    @GetMapping("/fault-types")
    public FaultTypeListResponse listFaultTypes() {
        return FaultTypeListResponse.from(catalogService.listFaultTypes());
    }
}
