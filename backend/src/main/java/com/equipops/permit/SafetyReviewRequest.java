package com.equipops.permit;

import java.util.List;

import com.equipops.shared.web.StrictField;

public record SafetyReviewRequest(
        @StrictField(required = true) Integer expected_version,
        @StrictField(required = true) List<SafetyDecisionInput> decisions) {
}
