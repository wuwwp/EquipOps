package com.equipops.repair;

import com.equipops.shared.web.StrictField;

public record AcceptanceRequest(
        @StrictField(required = true) String result,
        @StrictField(nullable = true) String comment,
        @StrictField(nullable = true) String rework_reason) {
}
