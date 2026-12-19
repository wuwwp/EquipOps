package com.equipops.identity.web;

import com.equipops.identity.TechnicianSummary;

public record UserSummary(long id, String display_name, String workshop, boolean enabled) {

    public static UserSummary from(TechnicianSummary technician) {
        return new UserSummary(
                technician.id(), technician.displayName(), technician.workshop(), technician.enabled());
    }
}
