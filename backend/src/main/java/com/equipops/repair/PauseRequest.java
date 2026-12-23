package com.equipops.repair;

import java.util.List;

import com.equipops.shared.web.StrictField;

public record PauseRequest(
        @StrictField(required = true) String reason,
        @StrictField(nullable = true) String note,
        @StrictField(required = true) List<PausePartRequest> parts) {
}