package com.equipops.inventory;

import java.util.LinkedHashMap;
import java.util.Map;

import com.equipops.inventory.InventoryRepository.SparePartRecord;

/**
 * Frozen before/after stock fields shared by all spare-part audit rows.
 */
final class StockAuditFields {

    private StockAuditFields() {
    }

    static Map<String, Object> of(SparePartRecord part) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("on_hand_quantity", part.onHandQuantity());
        map.put("reserved_quantity", part.reservedQuantity());
        map.put("available_quantity", part.availableQuantity());
        map.put("issued_quantity", part.issuedQuantity());
        map.put("returned_quantity", part.returnedQuantity());
        return map;
    }
}
