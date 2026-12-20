package com.equipops.permit;

import com.equipops.shared.web.StrictField;

public record SafetyDecisionInput(
        @StrictField(required = true) String check_code,
        @StrictField(required = true) String decision,
        @StrictField(nullable = true) String comment) {
}
