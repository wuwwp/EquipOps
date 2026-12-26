package com.equipops.repair;

import com.equipops.shared.web.StrictField;

public record ContinueRepairRequest(
        @StrictField(required = true) Integer expected_permit_version,
        @StrictField(required = true) Long expected_pause_id,
        @StrictField(required = true) Boolean conditions_unchanged) {
}