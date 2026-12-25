package com.equipops.shared.security;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class AuthzDenialWebMvcConfig implements WebMvcConfigurer {

    private final RequiredPermissionInterceptor requiredPermissionInterceptor;

    public AuthzDenialWebMvcConfig(RequiredPermissionInterceptor requiredPermissionInterceptor) {
        this.requiredPermissionInterceptor = requiredPermissionInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(requiredPermissionInterceptor);
    }
}