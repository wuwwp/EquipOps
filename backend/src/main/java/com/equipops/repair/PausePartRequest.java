package com.equipops.repair;

import java.math.BigDecimal;

import com.equipops.shared.web.StrictField;

public record PausePartRequest(
        @StrictField(required = true) Long part_id,
        @StrictField(required = true) BigDecimal quantity) {
}