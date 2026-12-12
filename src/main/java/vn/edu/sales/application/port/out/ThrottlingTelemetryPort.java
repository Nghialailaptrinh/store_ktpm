package vn.edu.sales.application.port.out;

public interface ThrottlingTelemetryPort {

    ThrottlingSnapshot snapshot();

    default void reconfigureForBenchmark(
            Boolean enabled,
            Integer highActiveRequests,
            Integer lowActiveRequests,
            Integer highDbWaiting,
            Integer lowDbWaiting,
            boolean resetMetrics
    ) {
    }

    record ThrottlingSnapshot(
            boolean enabled,
            String state,
            int inFlightRequests,
            int highActiveRequestsThreshold,
            int lowActiveRequestsThreshold,
            long shedNonEssentialCount,
            long emergencyRejectedCount,
            long stateTransitionsCount
    ) {}
}
