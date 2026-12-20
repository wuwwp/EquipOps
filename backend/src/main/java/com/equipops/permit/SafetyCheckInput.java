package com.equipops.permit;

import com.equipops.shared.web.StrictField;

public record SafetyCheckInput(
        @StrictField(required = true) String check_code,
        @StrictField(required = true) Boolean satisfied,
        @StrictField(nullable = true) String evidence) {
}
