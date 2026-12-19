package com.equipops.catalog.web;

import java.util.List;

import com.equipops.catalog.CatalogRepository.FaultTypeRecord;

public record FaultTypeListResponse(List<FaultTypeResponse> items) {

    public static FaultTypeListResponse from(List<FaultTypeRecord> faultTypes) {
        return new FaultTypeListResponse(faultTypes.stream().map(FaultTypeResponse::from).toList());
    }
}
