package vn.edu.sales.application.port.out;

import java.util.Map;

public interface ResilienceTelemetryPort {

    String resilienceMode();

    Map<String, ProviderResilienceSnapshot> snapshots();

    boolean isProviderDegraded(String providerKey);

    default boolean isOutboundEmailRateLimitEnabled() {
        return true;
    }

    default void reconfigureForBenchmark(
            String resilienceMode,
            Boolean bulkheadIsolated,
            Boolean outboundEmailRateLimitEnabled,
            boolean resetMetrics
    ) {
    }

    default void reconfigureOutboundTargetForBenchmark(
            String outboundBaseUrl,
            String outboundProviderApiKey
    ) {
    }

    default String outboundBaseUrl() {
        return "";
    }

    default boolean outboundHasProviderApiKey() {
        return false;
    }

    record ProviderResilienceSnapshot(
            String providerKey,
            String circuitBreakerState,
            Float failureRatePct,
            int bufferedCalls,
            int failedCalls,
            long notPermittedCalls,
            int bulkheadAvailableConcurrentCalls,
            int bulkheadMaxAllowedConcurrentCalls,
            long bulkheadRejectedCount,
            long retryAttemptsCount,
            Long lastCallLatencyMs,
            boolean degraded
    ) {}
}
