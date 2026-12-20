package com.equipops.permit;

import java.util.List;

import com.equipops.shared.web.StrictField;

public record SafetyConfirmationRequest(
        @StrictField(required = true) Integer expected_version,
        @StrictField(required = true) List<SafetyCheckInput> checks) {
}
