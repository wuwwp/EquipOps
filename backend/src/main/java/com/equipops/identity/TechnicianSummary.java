package com.equipops.identity;

/**
 * Read-only technician row for the supervisor's dispatch/transfer picker.
 */
public record TechnicianSummary(long id, String displayName, String workshop, boolean enabled) {
}
