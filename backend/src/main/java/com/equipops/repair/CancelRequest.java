package com.equipops.repair;

import com.equipops.shared.web.StrictField;

public record CancelRequest(@StrictField(required = true) String reason) {
}
