package com.equipops.shared.security;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import com.equipops.identity.UserRepository;
import com.equipops.shared.config.EquipOpsProperties;

import tools.jackson.databind.json.JsonMapper;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableScheduling
public class SessionSecurityConfig {

    @Bean
    public SessionSecuritySettings sessionSecuritySettings(EquipOpsProperties properties, Environment environment) {
        return SessionSecuritySettings.from(properties, environment);
    }

    @Bean
    public SessionRepository sessionRepository(ObjectProvider<DataSource> dataSourceProvider,
                                               JdbcTemplate jdbcTemplate,
                                               ObjectProvider<UserRepository> userRepositoryProvider) {
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource != null) {
            return new JdbcSessionRepository(jdbcTemplate);
        }
        return new InMemorySessionRepository(userRepositoryProvider);
    }

    @Bean
    public SessionService sessionService(SessionRepository sessionRepository,
                                         SessionSecuritySettings settings,
                                         java.time.Clock clock,
                                         org.springframework.context.ApplicationEventPublisher events) {
        return new SessionService(sessionRepository, settings, clock, events);
    }

    @Bean
    public CsrfTokenRepository csrfTokenRepository(SessionSecuritySettings settings) {
        CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieName(settings.csrfCookieName());
        repository.setHeaderName(SessionSecuritySettings.CSRF_HEADER_NAME);
        repository.setParameterName("_csrf");
        repository.setCookiePath("/");
        repository.setCookieCustomizer(builder -> builder
                .path("/")
                .secure(settings.secure())
                .sameSite(SessionCookieService.SAME_SITE)
                .httpOnly(false));
        return repository;
    }

    @Bean
    public SessionCookieService sessionCookieService(SessionSecuritySettings settings,
                                                     CsrfTokenRepository csrfTokenRepository) {
        return new SessionCookieService(settings, csrfTokenRepository);
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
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
    public CsrfAccessDeniedHandler csrfAccessDeniedHandler(RestAuthenticationEntryPoint entryPoint,
                                                           JsonMapper jsonMapper) {
        return new CsrfAccessDeniedHandler(entryPoint, jsonMapper);
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   SessionService sessionService,
                                                   SessionCookieService cookieService,
                                                   CsrfTokenRepository csrfTokenRepository,
                                                   CsrfAccessDeniedHandler csrfAccessDeniedHandler,
                                                   RestAuthenticationEntryPoint authenticationEntryPoint,
                                                   RestAccessDeniedHandler accessDeniedHandler,
                                                   JsonMapper jsonMapper) throws Exception {
        RequestMatcher machineAlarm = PathPatternRequestMatcher.pathPattern(
                HttpMethod.POST, SecurityRequestMatchers.ALARM_PATH);
        RequestMatcher machineRecovery = PathPatternRequestMatcher.pathPattern(
                HttpMethod.POST, SecurityRequestMatchers.ALARM_RECOVERY_PATH);
        RequestMatcher health = PathPatternRequestMatcher.pathPattern(
                HttpMethod.GET, SecurityRequestMatchers.HEALTH_PATH);
        RequestMatcher prometheus = PathPatternRequestMatcher.pathPattern(
                HttpMethod.GET, SecurityRequestMatchers.PROMETHEUS_PATH);
        RequestMatcher login = PathPatternRequestMatcher.pathPattern(
                HttpMethod.POST, SecurityRequestMatchers.LOGIN_PATH);
        RequestMatcher logout = PathPatternRequestMatcher.pathPattern(
                HttpMethod.POST, SecurityRequestMatchers.LOGOUT_PATH);

        org.springframework.security.web.csrf.CsrfFilter customCsrfFilter =
                new org.springframework.security.web.csrf.CsrfFilter(csrfTokenRepository);
        customCsrfFilter.setRequestHandler(new HeaderOnlyCsrfTokenRequestHandler());
        customCsrfFilter.setAccessDeniedHandler(csrfAccessDeniedHandler);
        customCsrfFilter.setRequireCsrfProtectionMatcher(request -> {
            String method = request.getMethod();
            String path = SecurityRequestMatchers.applicationPath((jakarta.servlet.http.HttpServletRequest) request);
            return SecurityRequestMatchers.requiresCsrf(method, path);
        });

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
                        .requestMatchers(login).permitAll()
                        .requestMatchers(logout).permitAll()
                        .requestMatchers(machineAlarm).permitAll()
                        .requestMatchers(machineRecovery).permitAll()
                        .requestMatchers(health).permitAll()
                        .requestMatchers(prometheus).permitAll()
                        .requestMatchers("/ws/**").authenticated()
                        .anyRequest().authenticated())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .addFilterAfter(new SessionAuthenticationFilter(sessionService, cookieService, jsonMapper),
                        SecurityContextHolderFilter.class)
                .addFilterAfter(customCsrfFilter, SessionAuthenticationFilter.class)
                .addFilterAfter(new CsrfCookieInitializationFilter(cookieService), CsrfFilter.class);
        return http.build();
    }
}