package com.equipops.identity.web;

import com.equipops.identity.CurrentUserProfile;
import com.equipops.identity.LoginSuccess;
import com.equipops.shared.security.JwtClaims;

public record LoginResponse(String access_token, String token_type, int expires_in, UserProfile user) {

    public static LoginResponse from(LoginSuccess success) {
        return new LoginResponse(
                success.token().value(),
                "Bearer",
                (int) JwtClaims.TOKEN_TTL.toSeconds(),
                UserProfile.from(CurrentUserProfile.from(success.user())));
    }
}
