package com.equipops.sla;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configurable simplified SLA targets. Values are read when a work order is
 * created; later configuration changes only affect newly created orders.
 */
@ConfigurationProperties(prefix = "equipops.sla")
public class SlaProperties {

    private Duration responseA = Duration.ofMinutes(30);
    private Duration responseB = Duration.ofMinutes(60);
    private Duration responseC = Duration.ofMinutes(240);
    private Duration resolveA = Duration.ofMinutes(240);
    private Duration resolveB = Duration.ofMinutes(480);
    private Duration resolveC = Duration.ofMinutes(1440);

    public Duration responseDuration(String slaClass) {
        return switch (slaClass == null ? "" : slaClass) {
            case "A" -> responseA;
            case "B" -> responseB;
            case "C" -> responseC;
            default -> throw new IllegalArgumentException("Unknown SLA class: " + slaClass);
        };
    }

    public Duration resolveDuration(String slaClass) {
        return switch (slaClass == null ? "" : slaClass) {
            case "A" -> resolveA;
            case "B" -> resolveB;
            case "C" -> resolveC;
            default -> throw new IllegalArgumentException("Unknown SLA class: " + slaClass);
        };
    }

    public Duration getResponseA() {
        return responseA;
    }

    public void setResponseA(Duration responseA) {
        this.responseA = responseA;
    }

    public Duration getResponseB() {
        return responseB;
    }

    public void setResponseB(Duration responseB) {
        this.responseB = responseB;
    }

    public Duration getResponseC() {
        return responseC;
    }

    public void setResponseC(Duration responseC) {
        this.responseC = responseC;
    }

    public Duration getResolveA() {
        return resolveA;
    }

    public void setResolveA(Duration resolveA) {
        this.resolveA = resolveA;
    }

    public Duration getResolveB() {
        return resolveB;
    }

    public void setResolveB(Duration resolveB) {
        this.resolveB = resolveB;
    }

    public Duration getResolveC() {
        return resolveC;
    }

    public void setResolveC(Duration resolveC) {
        this.resolveC = resolveC;
    }
}