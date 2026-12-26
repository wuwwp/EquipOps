package com.equipops.shared.security;

import java.util.ArrayList;
import java.util.List;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;

/** Authenticated session principal with live role-derived authorities. */
public final class SessionAuthenticationToken extends AbstractAuthenticationToken {

    private final SessionUserPrincipal principal;

    private SessionAuthenticationToken(SessionUserPrincipal principal, List<GrantedAuthority> authorities) {
        super(authorities);
        this.principal = principal;
        setAuthenticated(true);
    }

    public static SessionAuthenticationToken authenticated(SessionUserPrincipal principal, Role role) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority(role.authority()));
        for (Permission permission : RolePermissions.permissions(role)) {
            authorities.add(new SimpleGrantedAuthority(permission.code()));
        }
        return new SessionAuthenticationToken(principal, authorities);
    }

    @Override
    public Object getCredentials() {
        return null;
    }

    @Override
    public SessionUserPrincipal getPrincipal() {
        return principal;
    }

    @Override
    public String getName() {
        return principal.getName();
    }
}