package com.equipops.identity.web;

import com.equipops.identity.CurrentUserProfile;

public record UserProfile(long id, String username, String display_name, String role, String workshop) {

    public static UserProfile from(CurrentUserProfile profile) {
        return new UserProfile(
                profile.id(),
                profile.username(),
                profile.displayName(),
                profile.role(),
                profile.workshop());
    }
}
