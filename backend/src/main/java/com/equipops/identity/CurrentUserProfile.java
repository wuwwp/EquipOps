package com.equipops.identity;

public record CurrentUserProfile(long id, String username, String displayName, String role, String workshop) {

    public static CurrentUserProfile from(UserAccount user) {
        return new CurrentUserProfile(
                user.id(),
                user.username(),
                user.displayName(),
                user.role().code(),
                user.workshop());
    }
}
