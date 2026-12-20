package com.equipops.identity.web;

import com.equipops.shared.web.StrictField;

public record LoginRequest(
        @StrictField(required = true) String username,
        @StrictField(required = true) String password) {
}
