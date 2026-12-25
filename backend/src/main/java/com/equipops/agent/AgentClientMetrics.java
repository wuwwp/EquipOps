package com.equipops.agent;

import java.time.Duration;

import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Java -> Python Agent 调用的统一指标出口。
 *
 * <p>只允许受控 outcome 枚举作为标签，避免高基数或敏感信息进入 Prometheus。
 */
@Component
public class AgentClientMetrics {

    public static final String CALLS_METRIC = "equipops.backend.agent.calls";
    public static final String DURATION_METRIC = "equipops.backend.agent.call.duration";
    public static final String OK = "ok";
    public static final String UNEXPECTED = "unexpected";

    private final MeterRegistry registry;

    public AgentClientMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void record(String outcome, long durationNanos) {
        String safeOutcome = normalizeOutcome(outcome);
        Counter.builder(CALLS_METRIC)
                .description("Java to Python Agent /advise calls by final outcome")
                .tag("outcome", safeOutcome)
                .register(registry)
                .increment();
        Timer.builder(DURATION_METRIC)
                .description("Java to Python Agent /advise call duration")
                .tag("outcome", safeOutcome)
                .publishPercentileHistogram()
                .register(registry)
                .record(Duration.ofNanos(Math.max(0L, durationNanos)));
    }

    static String normalizeOutcome(String outcome) {
        if (outcome == null) {
            return UNEXPECTED;
        }
        return switch (outcome) {
            case OK,
                 "timeout",
                 "unreachable",
                 "unauthorized",
                 "non_200",
                 "invalid_response" -> outcome;
            default -> UNEXPECTED;
        };
    }
}