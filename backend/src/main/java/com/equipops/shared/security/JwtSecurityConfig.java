package com.equipops.shared.security;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import javax.crypto.SecretKey;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;

import com.equipops.shared.config.EquipOpsProperties;

import tools.jackson.databind.json.JsonMapper;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class JwtSecurityConfig {

    @Bean
    public JwtKeyRing jwtKeyRing(EquipOpsProperties properties) {
        return JwtKeyRing.from(properties.auth());
    }

    @Bean
    public JwtEncoder jwtEncoder(JwtKeyRing keyRing) {
        return NimbusJwtEncoder.withSecretKey(keyRing.current())
                .algorithm(MacAlgorithm.HS256)
                .build();
    }

    @Bean
    public JwtDecoder jwtDecoder(JwtKeyRing keyRing, Clock clock) {
        OAuth2TokenValidator<Jwt> validator = tokenValidator(clock);
        List<JwtDecoder> decoders = new ArrayList<>();
        for (SecretKey key : keyRing.verificationKeys()) {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                    .macAlgorithm(MacAlgorithm.HS256)
                    .build();
            decoder.setJwtValidator(validator);
            decoders.add(decoder);
        }
        return new RotatingJwtDecoder(decoders);
    }

    @Bean
    public JwtTokenService jwtTokenService(JwtEncoder jwtEncoder, Clock clock) {
        return new JwtTokenService(jwtEncoder, clock);
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(JwtSecurityConfig::authorities);
        return converter;
    }

    @Bean
    public RestAuthenticationEntryPoint authenticationEntryPoint(JsonMapper jsonMapper) {
        return new RestAuthenticationEntryPoint(jsonMapper);
    }

    @Bean
    public RestAccessDeniedHandler accessDeniedHandler(JsonMapper jsonMapper,
                                                       AuthzDenialLogger authzDenialLogger) {
        return new RestAccessDeniedHandler(jsonMapper, authzDenialLogger);
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   JwtDecoder jwtDecoder,
                                                   JwtAuthenticationConverter jwtAuthenticationConverter,
                                                   RestAuthenticationEntryPoint authenticationEntryPoint,
                                                   RestAccessDeniedHandler accessDeniedHandler) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(cache -> cache.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives("default-src 'self'"))
                        .contentTypeOptions(Customizer.withDefaults())
                        .frameOptions(frame -> frame.deny())
                        .referrerPolicy(referrer -> referrer.policy(
                                ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/integrations/alarms").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/integrations/alarms/recovery").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        // Prometheus 仅在 Compose 内网抓取；Nginx 对 /actuator/* 返回 404，backend 不映射宿主机端口。
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus").permitAll()
                        .requestMatchers("/ws/**").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .jwt(jwt -> jwt.decoder(jwtDecoder)
                                .jwtAuthenticationConverter(jwtAuthenticationConverter))
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler));
        return http.build();
    }

    private static OAuth2TokenValidator<Jwt> tokenValidator(Clock clock) {
        JwtTimestampValidator timestampValidator = new JwtTimestampValidator(JwtClaims.CLOCK_SKEW);
        timestampValidator.setClock(clock);
        return new DelegatingOAuth2TokenValidator<>(
                timestampValidator,
                new JwtIssuerValidator(JwtClaims.ISSUER),
                audienceValidator(),
                claimValidator());
    }

    private static OAuth2TokenValidator<Jwt> audienceValidator() {
        return jwt -> {
            List<String> audience;
            try {
                audience = jwt.getAudience();
            } catch (RuntimeException exception) {
                audience = null;
            }
            if (audience != null && audience.contains(JwtClaims.AUDIENCE)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "The required audience is missing", null));
        };
    }

    private static OAuth2TokenValidator<Jwt> claimValidator() {
        return jwt -> {
            List<OAuth2Error> errors = new ArrayList<>();
            if (jwt.getExpiresAt() == null) {
                errors.add(invalidClaim("The exp claim is required"));
            }
            Object role = jwt.getClaim(JwtClaims.ROLE);
            if (!(role instanceof String roleCode) || Role.fromClaim(roleCode).isEmpty()) {
                errors.add(invalidClaim("The role claim must be one of the four phase 1 roles"));
            }
            String subject = jwt.getSubject();
            if (!isPositiveLong(subject)) {
                errors.add(invalidClaim("The sub claim must be a positive user id"));
            }
            Object username = jwt.getClaim(JwtClaims.USERNAME);
            if (!(username instanceof String usernameText) || usernameText.isBlank()) {
                errors.add(invalidClaim("The username claim is required"));
            }
            Object workshop = jwt.getClaim(JwtClaims.WORKSHOP);
            if (workshop != null && !(workshop instanceof String)) {
                errors.add(invalidClaim("The workshop claim must be a string or null"));
            }
            return errors.isEmpty()
                    ? OAuth2TokenValidatorResult.success()
                    : OAuth2TokenValidatorResult.failure(errors);
        };
    }

    private static OAuth2Error invalidClaim(String description) {
        return new OAuth2Error("invalid_token", description, null);
    }

    private static boolean isPositiveLong(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            return Long.parseLong(value) > 0;
        } catch (NumberFormatException exception) {
            return false;
        }
    }

    private static Collection<GrantedAuthority> authorities(Jwt jwt) {
        Object rawRole = jwt.getClaim(JwtClaims.ROLE);
        if (!(rawRole instanceof String roleCode)) {
            return List.of();
        }
        return Role.fromClaim(roleCode)
                .<Collection<GrantedAuthority>>map(role -> {
                    List<GrantedAuthority> authorities = new ArrayList<>();
                    authorities.add(new SimpleGrantedAuthority(role.authority()));
                    for (Permission permission : RolePermissions.permissions(role)) {
                        authorities.add(new SimpleGrantedAuthority(permission.code()));
                    }
                    return authorities;
                })
                .orElse(List.of());
    }
}
