package com.equipops.shared.security;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class AuthzDenialWebMvcConfig implements WebMvcConfigurer {

    private final RequiredPermissionInterceptor requiredPermissionInterceptor;
    private final ActorConsistencyInterceptor actorConsistencyInterceptor;

    public AuthzDenialWebMvcConfig(RequiredPermissionInterceptor requiredPermissionInterceptor,
                                   ActorConsistencyInterceptor actorConsistencyInterceptor) {
        this.requiredPermissionInterceptor = requiredPermissionInterceptor;
        this.actorConsistencyInterceptor = actorConsistencyInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(actorConsistencyInterceptor);
        registry.addInterceptor(requiredPermissionInterceptor);
    }
}