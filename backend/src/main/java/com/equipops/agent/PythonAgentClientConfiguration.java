package com.equipops.agent;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 显式装配 Python Agent 客户端：传输实现与可观测装饰器分离，避免业务 Service 直接感知埋点。
 */
@Configuration
public class PythonAgentClientConfiguration {

    @Bean
    public PythonAgentClient pythonAgentClient(AgentAdviceProperties properties, AgentClientMetrics metrics) {
        return new ObservedPythonAgentClient(new HttpPythonAgentClient(properties), metrics);
    }
}