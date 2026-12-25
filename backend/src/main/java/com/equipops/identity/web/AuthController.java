package com.equipops.identity.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.StrictRequestBody;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public LoginResponse login(@RequestBody(required = false) byte[] rawBodyBytes,
                               HttpServletRequest httpRequest) {
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        LoginRequest request = StrictJson.bind(rawBody, LoginRequest.class);
        return LoginResponse.from(authService.login(
                request.username(), request.password(), httpRequest.getRemoteAddr()));
    }

    @GetMapping("/me")
    @PreAuthorize("hasAuthority('auth:me')")
    public UserProfile me(@AuthenticationPrincipal Jwt jwt) {
        return UserProfile.from(authService.currentUser(jwt));
    }
}
