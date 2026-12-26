package com.equipops.identity;

import java.util.Objects;

import com.equipops.shared.security.Permission;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.RolePermissions;

/**
 * Decides whether an account's security attributes changed in a way that must
 * revoke every existing session in the same transaction. Permission sets are
 * compared instead of role names because the four roles are not a hierarchy.
 */
public final class AccountSecurityPolicy {

    private AccountSecurityPolicy() {
    }

    public static boolean requiresSessionRevocation(UserAccount before, UserAccount after) {
        Objects.requireNonNull(before, "before");
        Objects.requireNonNull(after, "after");
        if (!Objects.equals(before.passwordHash(), after.passwordHash())) {
            return true;
        }
        return requiresSessionRevocation(
                before.role(), before.workshop(), before.enabled(),
                after.role(), after.workshop(), after.enabled());
    }

    public static boolean requiresSessionRevocation(Role beforeRole, String beforeWorkshop, boolean beforeEnabled,
                                                    Role afterRole, String afterWorkshop, boolean afterEnabled) {
        Objects.requireNonNull(beforeRole, "beforeRole");
        Objects.requireNonNull(afterRole, "afterRole");
        if (beforeEnabled != afterEnabled) {
            return true;
        }
        for (Permission permission : RolePermissions.permissions(afterRole)) {
            if (!RolePermissions.grants(beforeRole, permission)) {
                return true;
            }
        }
        return false;
    }
}