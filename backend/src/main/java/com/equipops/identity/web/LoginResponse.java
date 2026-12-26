package com.equipops.identity.web;

import com.equipops.identity.CurrentUserProfile;
import com.equipops.identity.LoginSuccess;

public record LoginResponse(UserProfile user) {

    public static LoginResponse from(LoginSuccess success) {
        return new LoginResponse(UserProfile.from(CurrentUserProfile.from(success.user())));
    }
}