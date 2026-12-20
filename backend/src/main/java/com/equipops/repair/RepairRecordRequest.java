package com.equipops.repair;

import java.math.BigDecimal;

import com.equipops.shared.web.StrictField;

public record RepairRecordRequest(
        @StrictField(required = true) String cause,
        @StrictField(required = true) String measures,
        @StrictField(required = true) String test_result,
        @StrictField(required = true) BigDecimal labor_hours) {
}
