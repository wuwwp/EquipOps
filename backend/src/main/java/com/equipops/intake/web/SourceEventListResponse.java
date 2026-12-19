package com.equipops.intake.web;

import java.util.List;

import com.equipops.intake.SourceEventService.PageResult;

public record SourceEventListResponse(List<SourceEventResponse> items, int page, int size, long total) {

    public static SourceEventListResponse from(PageResult result) {
        return new SourceEventListResponse(
                result.items().stream().map(SourceEventResponse::from).toList(),
                result.page(),
                result.size(),
                result.total());
    }
}
