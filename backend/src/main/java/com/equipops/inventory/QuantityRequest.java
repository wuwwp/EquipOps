package com.equipops.inventory;

import java.math.BigDecimal;

import com.equipops.shared.web.StrictField;

public record QuantityRequest(@StrictField(required = true) BigDecimal quantity) {
}
