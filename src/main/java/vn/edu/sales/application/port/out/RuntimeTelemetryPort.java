package vn.edu.sales.application.port.out;

public interface RuntimeTelemetryPort {
    Snapshot snapshot();

    record Snapshot(
            long sqlQueryCount,
            long sqlTotalTimeMicros,
            long primarySqlQueryCount,
            long primarySqlTotalTimeMicros,
            long replicaSqlQueryCount,
            long replicaSqlTotalTimeMicros,
            int poolActive,
            int poolIdle,
            int poolTotal,
            int poolWaiting,
            int replicaPoolActive,
            int replicaPoolIdle,
            int replicaPoolTotal,
            int replicaPoolWaiting,
            boolean clusterConfigured,
            Boolean replicaHealthy,
            Long replicaLagSeconds
    ) {
    }
}
