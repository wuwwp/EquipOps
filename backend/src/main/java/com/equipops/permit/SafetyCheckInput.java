package com.equipops.permit;

public record SafetyCheckInput(String check_code, Boolean satisfied, String evidence) {
}
