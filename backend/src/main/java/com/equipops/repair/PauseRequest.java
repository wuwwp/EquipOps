package com.equipops.repair;

import com.equipops.shared.web.StrictField;

public record PauseRequest(
        @StrictField(required = true) String reason,
        @StrictField(nullable = true) String note) {
}
