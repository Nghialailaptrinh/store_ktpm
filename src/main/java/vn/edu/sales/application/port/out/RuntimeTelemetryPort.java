package vn.edu.sales.application.port.out;

public interface RuntimeTelemetryPort {
    Snapshot snapshot();

    record Snapshot(
            long sqlQueryCount,
            long sqlTotalTimeMicros,
            int poolActive,
            int poolIdle,
            int poolTotal,
            int poolWaiting
    ) {
    }
}
