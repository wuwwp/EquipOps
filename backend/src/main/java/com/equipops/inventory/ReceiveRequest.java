package com.equipops.inventory;

import java.math.BigDecimal;

import com.equipops.shared.web.StrictField;

public record ReceiveRequest(
        @StrictField(required = true) BigDecimal quantity,
        @StrictField(nullable = true) String note) {
}
