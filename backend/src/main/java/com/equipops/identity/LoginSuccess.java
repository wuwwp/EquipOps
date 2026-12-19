package com.equipops.identity;

import com.equipops.shared.security.JwtTokenService.IssuedToken;

public record LoginSuccess(IssuedToken token, UserAccount user) {
}
