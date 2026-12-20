package com.equipops.workorder;

import com.equipops.shared.web.StrictField;

public record DispatchRequest(@StrictField(required = true) Long technician_id) {
}
