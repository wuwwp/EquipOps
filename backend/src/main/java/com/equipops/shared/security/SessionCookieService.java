package com.equipops.shared.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.stereotype.Component;

/**
 * Centralized cookie writing so HttpOnly/Secure/SameSite/Path attributes and
 * production vs demo names cannot drift between login, logout and filters.
 */
@Component
public class SessionCookieService {

    public static final String SAME_SITE = "Lax";

    private final SessionSecuritySettings settings;
    private final CsrfTokenRepository csrfTokenRepository;

    public SessionCookieService(SessionSecuritySettings settings, CsrfTokenRepository csrfTokenRepository) {
        this.settings = settings;
        this.csrfTokenRepository = csrfTokenRepository;
    }

    /** Returns the single valid session cookie, or null when missing/duplicated/malformed. */
    public String readSessionId(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        String found = null;
        int count = 0;
        for (Cookie cookie : cookies) {
            if (settings.cookieName().equals(cookie.getName())) {
                count++;
                found = cookie.getValue();
            }
        }
        if (count != 1 || !SessionIdGenerator.isValidRawId(found)) {
            return null;
        }
        return found;
    }

    public void writeSessionCookie(HttpServletResponse response, String rawSessionId) {
        ResponseCookie cookie = ResponseCookie.from(settings.cookieName(), rawSessionId)
                .httpOnly(true)
                .secure(settings.secure())
                .sameSite(SAME_SITE)
                .path("/")
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public void clearSessionCookie(HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from(settings.cookieName(), "")
                .httpOnly(true)
                .secure(settings.secure())
                .sameSite(SAME_SITE)
                .path("/")
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public void clearCsrfCookie(HttpServletRequest request, HttpServletResponse response) {
        csrfTokenRepository.saveToken(null, request, response);
    }

    /**
     * Rotates the CSRF token after login commits. The old raw token remains
     * readable as a cookie until overwritten here; any old header then fails.
     */
    public CsrfToken rotateCsrfToken(HttpServletRequest request, HttpServletResponse response) {
        CsrfToken token = csrfTokenRepository.generateToken(request);
        csrfTokenRepository.saveToken(token, request, response);
        return token;
    }

    /** Creates and persists a CSRF cookie if the request has none. */
    public CsrfToken ensureCsrfCookie(HttpServletRequest request, HttpServletResponse response) {
        CsrfToken existing = csrfTokenRepository.loadToken(request);
        if (existing != null) {
            return existing;
        }
        CsrfToken token = csrfTokenRepository.generateToken(request);
        csrfTokenRepository.saveToken(token, request, response);
        return token;
    }

    public SessionSecuritySettings settings() {
        return settings;
    }
}