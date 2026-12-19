package com.equipops.shared.security;

import java.util.Optional;

/**
 * Phase 1 role vocabulary. JWT uses the lower-case code in the singular
 * {@code role} claim; Spring Security uses the upper-case authority.
 */
public enum Role {
    OPERATOR("operator"),
    TECHNICIAN("technician"),
    SUPERVISOR("supervisor"),
    STOREKEEPER("storekeeper");

    private final String code;

    Role(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public String authority() {
        return "ROLE_" + name();
    }

    public static Optional<Role> fromClaim(String code) {
        if (code == null) {
            return Optional.empty();
        }
        for (Role role : values()) {
            if (role.code.equals(code)) {
                return Optional.of(role);
            }
        }
        return Optional.empty();
    }
}
