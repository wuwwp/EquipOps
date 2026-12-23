package com.equipops.intake.web;

import java.util.List;

import com.equipops.intake.AlarmEpisodeService.AlarmEpisodePage;

public record AlarmEpisodeListResponse(
        List<AlarmEpisodeResponse> items,
        int page,
        int size,
        long total) {

    public static AlarmEpisodeListResponse from(AlarmEpisodePage result) {
        return new AlarmEpisodeListResponse(
                result.items().stream().map(AlarmEpisodeResponse::from).toList(),
                result.page(),
                result.size(),
                result.total());
    }
}