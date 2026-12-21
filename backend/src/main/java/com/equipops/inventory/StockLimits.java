package com.equipops.inventory;

import java.math.BigDecimal;
import java.util.Map;

import org.springframework.http.HttpStatus;

import com.equipops.shared.web.ApiException;

/**
 * Frozen stock quantity bounds: a single request is capped at 12,2 decimal
 * digits, while persisted cumulative columns use decimal(20,2).
 */
public final class StockLimits {

    public static final BigDecimal MAX_QUANTITY = new BigDecimal("9999999999.99");
    public static final BigDecimal MAX_CUMULATIVE_QUANTITY = new BigDecimal("999999999999999999.99");

    private StockLimits() {
    }

    public static void requireWithinCumulativeLimit(BigDecimal targetQuantity) {
        if (targetQuantity.compareTo(MAX_CUMULATIVE_QUANTITY) > 0) {
            throw stockLimitExceeded();
        }
    }

    public static ApiException stockLimitExceeded() {
        return new ApiException(HttpStatus.CONFLICT, "STOCK_LIMIT_EXCEEDED",
                "库存累计数量超出上限", Map.of(), null);
    }
}
