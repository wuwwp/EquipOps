package com.equipops.identity.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.LoginSuccess;
import com.equipops.shared.security.SessionCookieService;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.StrictRequestBody;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final SessionCookieService cookieService;

    public AuthController(AuthService authService, SessionCookieService cookieService) {
        this.authService = authService;
        this.cookieService = cookieService;
    }

    @PostMapping("/login")
    public LoginResponse login(@RequestBody(required = false) byte[] rawBodyBytes,
                               HttpServletRequest httpRequest,
                               HttpServletResponse httpResponse) {
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        LoginRequest request = StrictJson.bind(rawBody, LoginRequest.class);
        String oldSessionId = cookieService.readSessionId(httpRequest);
        LoginSuccess success = authService.login(
                request.username(), request.password(), httpRequest.getRemoteAddr(), oldSessionId);
        // Transaction has committed at this point: set the new session cookie,
        // rotate CSRF so the previous header value is no longer valid, and
        // prevent caching of the credential-bearing response.
        cookieService.writeSessionCookie(httpResponse, success.sessionId());
        cookieService.rotateCsrfToken(httpRequest, httpResponse);
        httpResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return LoginResponse.from(success);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        String sessionId = cookieService.readSessionId(httpRequest);
        authService.logout(sessionId);
        cookieService.clearSessionCookie(httpResponse);
        cookieService.clearCsrfCookie(httpRequest, httpResponse);
        httpResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
    }

    @GetMapping("/me")
    @PreAuthorize("hasAuthority('auth:me')")
    public UserProfile me(@AuthenticationPrincipal SessionUserPrincipal principal) {
        return UserProfile.from(authService.currentUser(principal));
    }
}