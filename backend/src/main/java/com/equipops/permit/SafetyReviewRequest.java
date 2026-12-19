package com.equipops.permit;

import java.util.List;

public record SafetyReviewRequest(Integer expected_version, List<SafetyDecisionInput> decisions) {
}
