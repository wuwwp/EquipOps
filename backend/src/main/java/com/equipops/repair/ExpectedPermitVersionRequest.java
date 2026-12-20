package com.equipops.repair;

import com.equipops.shared.web.StrictField;

public record ExpectedPermitVersionRequest(
        @StrictField(required = true) Integer expected_permit_version) {
}
