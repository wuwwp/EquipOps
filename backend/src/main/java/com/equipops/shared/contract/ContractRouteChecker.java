package com.equipops.shared.contract;

import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/**
 * Compares implementation routes (for example "GET /api/work-orders/{id}")
 * against the frozen OpenAPI 3.1 operation set.
 */
public final class ContractRouteChecker {

    private ContractRouteChecker() {
    }

    public record CheckResult(Set<String> extraRoutes, Set<String> missingRoutes) {

        public boolean hasDrift(boolean allowMissing) {
            return !extraRoutes.isEmpty() || (!allowMissing && !missingRoutes.isEmpty());
        }
    }

    public static CheckResult compare(Set<String> contractOperations, Set<String> implementedRoutes) {
        Set<String> extra = new TreeSet<>(implementedRoutes);
        extra.removeAll(contractOperations);
        Set<String> missing = new TreeSet<>(contractOperations);
        missing.removeAll(implementedRoutes);
        return new CheckResult(
                Collections.unmodifiableSet(extra),
                Collections.unmodifiableSet(missing));
    }

    /**
     * Fails when an implemented route is not declared in the contract, or when
     * {@code allowMissing} is false and a contract operation has no implementation.
     */
    public static void requireNoDrift(Set<String> contractOperations, Set<String> implementedRoutes,
                                      boolean allowMissing) {
        CheckResult result = compare(contractOperations, implementedRoutes);
        if (result.hasDrift(allowMissing)) {
            StringBuilder message = new StringBuilder("OpenAPI contract/implementation route drift detected.");
            if (!result.extraRoutes().isEmpty()) {
                message.append(" Implemented but not in contract: ").append(result.extraRoutes());
            }
            if (!allowMissing && !result.missingRoutes().isEmpty()) {
                message.append(" Contract operations not implemented: ").append(result.missingRoutes());
            }
            throw new IllegalStateException(message.toString());
        }
    }
}
