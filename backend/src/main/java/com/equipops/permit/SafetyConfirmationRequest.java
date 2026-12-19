package com.equipops.permit;

import java.util.List;

public record SafetyConfirmationRequest(Integer expected_version, List<SafetyCheckInput> checks) {
}
