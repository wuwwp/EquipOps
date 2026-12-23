package com.equipops.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "equipops.agent-advice")
public record AgentAdviceProperties(
        String baseUrl,
        Long totalBudgetMs,
        Long finishReserveMs,
        Integer httpMaxSeconds,
        String contextVersion) {

    public AgentAdviceProperties {
        baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "http://localhost:8000" : baseUrl;
        totalBudgetMs = totalBudgetMs == null ? 90_000L : totalBudgetMs;
        finishReserveMs = finishReserveMs == null ? 10_000L : finishReserveMs;
        httpMaxSeconds = httpMaxSeconds == null ? 120 : httpMaxSeconds;
        contextVersion = (contextVersion == null || contextVersion.isBlank()) ? "ai-context-v1" : contextVersion;
    }
}