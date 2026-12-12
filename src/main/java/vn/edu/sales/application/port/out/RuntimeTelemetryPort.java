package vn.edu.sales.application.port.out;

public interface RuntimeTelemetryPort {
    Snapshot snapshot();

    record PoolStats(
            int active,
            int idle,
            int total,
            int waiting
    ) {
    }

    record Snapshot(
            long sqlQueryCount,
            long sqlTotalTimeMicros,
            long primarySqlQueryCount,
            long primarySqlTotalTimeMicros,
            long replicaSqlQueryCount,
            long replicaSqlTotalTimeMicros,
            PoolStats primaryPool,
            PoolStats replicaPool,
            boolean clusterConfigured,
            Boolean replicaHealthy,
            Long replicaLagSeconds
    ) {
    }
}
