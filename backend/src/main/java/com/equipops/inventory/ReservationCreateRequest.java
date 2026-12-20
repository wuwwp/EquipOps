package com.equipops.inventory;

import java.math.BigDecimal;

import com.equipops.shared.web.StrictField;

public record ReservationCreateRequest(
        @StrictField(required = true) Long part_id,
        @StrictField(required = true) BigDecimal quantity) {
}
