package com.equipops.catalog.web;

import com.equipops.catalog.CatalogRepository.FaultTypeRecord;

public record FaultTypeResponse(String code, String name, String default_priority, String equipment_type) {

    public static FaultTypeResponse from(FaultTypeRecord faultType) {
        return new FaultTypeResponse(
                faultType.code(),
                faultType.name(),
                faultType.defaultPriority(),
                faultType.equipmentType());
    }
}
