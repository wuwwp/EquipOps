package com.equipops.identity;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.equipops.shared.security.Role;
import com.equipops.shared.security.SessionService;
import com.equipops.shared.web.ApiException;

/**
 * Controlled in-transaction maintenance entry for account security attributes.
 * Updates `user` and revokes sessions under the same transaction so an
 * escalation/disable/reset cannot leave a usable session behind.
 */
@Service
public class AccountMaintenanceService {

    private final UserRepository userRepository;
    private final SessionService sessionService;

    public AccountMaintenanceService(UserRepository userRepository, SessionService sessionService) {
        this.userRepository = userRepository;
        this.sessionService = sessionService;
    }

    @Transactional
    public ChangeResult updateAccess(long userId, Role role, String workshop, boolean enabled) {
        UserAccount before = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> ApiException.notFound("用户不存在"));
        boolean revoke = AccountSecurityPolicy.requiresSessionRevocation(
                before.role(), before.workshop(), before.enabled(),
                role, workshop, enabled);
        userRepository.updateAccess(userId, role, workshop, enabled);
        if (revoke) {
            sessionService.revokeAllForUserInCurrentTransaction(userId, "security_change");
        }
        return new ChangeResult(revoke);
    }

    @Transactional
    public void resetPassword(long userId, String newPasswordHash) {
        if (newPasswordHash == null || newPasswordHash.isBlank()) {
            throw ApiException.badRequest("密码哈希不能为空");
        }
        userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> ApiException.notFound("用户不存在"));
        userRepository.updatePasswordHash(userId, newPasswordHash);
        sessionService.revokeAllForUserInCurrentTransaction(userId, "password_reset");
    }

    public record ChangeResult(boolean sessionsRevoked) {
    }
}