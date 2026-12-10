package vn.edu.sales.api.system;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;

import java.util.Locale;

/**
 * Strictly separates Public Health (`/api/health`) from Internal Telemetry (`/api/internal/telemetry`) (H05):
 * - `/api/health`: public readiness probe returning minimal status only, with ZERO internal telemetry headers.
 * - `/api/internal/telemetry`: internal observability contract restricted to loopback Sidecar / benchmark runner
 *   or ADMIN role, and blocked at the public Nginx Gatekeeper (`403 BLOCKED_BY_GATEKEEPER`).
 */
@RestController
public class HealthController {
    private final ProductReadCache productCache;
    private final RuntimeTelemetryPort telemetry;

    @Autowired
    public HealthController(
            @Autowired(required = false) ProductReadCache productCache,
            @Autowired(required = false) RuntimeTelemetryPort telemetry
    ) {
        this.productCache = productCache;
        this.telemetry = telemetry;
    }

    @GetMapping("/api/health")
    public HealthResponse health() {
        return new HealthResponse("single-store-service", "UP", "base");
    }

    @GetMapping("/api/internal/telemetry")
    public ResponseEntity<InternalTelemetryResponse> internalTelemetry() {
        HttpHeaders headers = new HttpHeaders();
        CacheTelemetry cacheBody = null;
        if (productCache != null) {
            ProductReadCache.CacheStats stats = productCache.stats();
            headers.set("X-Cache-Hits", String.valueOf(stats.hitCount()));
            headers.set("X-Cache-Misses", String.valueOf(stats.missCount()));
            headers.set("X-Cache-Evictions", String.valueOf(stats.evictionCount()));
            headers.set("X-Cache-Hit-Rate", String.format(Locale.ROOT, "%.4f", stats.hitRate()));
            cacheBody = new CacheTelemetry(
                    stats.hitCount(),
                    stats.missCount(),
                    stats.evictionCount(),
                    stats.estimatedSize(),
                    stats.hitRate()
            );
        }

        DatabaseTelemetry dbBody = null;
        if (telemetry != null) {
            RuntimeTelemetryPort.Snapshot snap = telemetry.snapshot();
            headers.set("X-Sql-Queries", String.valueOf(snap.sqlQueryCount()));
            headers.set("X-Sql-Time-Us", String.valueOf(snap.sqlTotalTimeMicros()));
            headers.set("X-Primary-Sql-Queries", String.valueOf(snap.primarySqlQueryCount()));
            headers.set("X-Primary-Sql-Time-Us", String.valueOf(snap.primarySqlTotalTimeMicros()));
            headers.set("X-Replica-Sql-Queries", String.valueOf(snap.replicaSqlQueryCount()));
            headers.set("X-Replica-Sql-Time-Us", String.valueOf(snap.replicaSqlTotalTimeMicros()));
            headers.set("X-Cluster-Enabled", String.valueOf(snap.clusterConfigured()));

            RuntimeTelemetryPort.PoolStats pPool = snap.primaryPool();
            if (pPool != null) {
                headers.set("X-Pool-Active", String.valueOf(pPool.active()));
                headers.set("X-Pool-Idle", String.valueOf(pPool.idle()));
                headers.set("X-Pool-Total", String.valueOf(pPool.total()));
                headers.set("X-Pool-Waiting", String.valueOf(pPool.waiting()));
            }

            RuntimeTelemetryPort.PoolStats rPool = snap.replicaPool();
            if (snap.clusterConfigured()) {
                if (rPool != null) {
                    headers.set("X-Replica-Pool-Active", String.valueOf(rPool.active()));
                    headers.set("X-Replica-Pool-Idle", String.valueOf(rPool.idle()));
                    headers.set("X-Replica-Pool-Total", String.valueOf(rPool.total()));
                    headers.set("X-Replica-Pool-Waiting", String.valueOf(rPool.waiting()));
                }
                if (snap.replicaHealthy() != null) {
                    headers.set("X-Replica-Healthy", String.valueOf(snap.replicaHealthy()));
                }
                if (snap.replicaLagSeconds() != null) {
                    headers.set("X-Replica-Lag-Sec", String.valueOf(snap.replicaLagSeconds()));
                }
            }

            PrimaryTelemetry primaryNode = new PrimaryTelemetry(
                    snap.primarySqlQueryCount(),
                    snap.primarySqlTotalTimeMicros(),
                    pPool != null ? pPool.active() : null,
                    pPool != null ? pPool.idle() : null,
                    pPool != null ? pPool.total() : null,
                    pPool != null ? pPool.waiting() : null
            );
            ReplicaTelemetry replicaNode = new ReplicaTelemetry(
                    snap.clusterConfigured(),
                    snap.replicaHealthy(),
                    snap.replicaLagSeconds(),
                    snap.clusterConfigured() ? snap.replicaSqlQueryCount() : null,
                    snap.clusterConfigured() ? snap.replicaSqlTotalTimeMicros() : null,
                    rPool != null ? rPool.active() : null,
                    rPool != null ? rPool.idle() : null,
                    rPool != null ? rPool.total() : null,
                    rPool != null ? rPool.waiting() : null
            );
            dbBody = new DatabaseTelemetry(snap.sqlQueryCount(), snap.sqlTotalTimeMicros(), primaryNode, replicaNode);
        }

        return ResponseEntity.ok()
                .headers(headers)
                .body(new InternalTelemetryResponse("single-store-service", "UP", dbBody, cacheBody));
    }

    public record HealthResponse(String service, String status, String stage) {}

    public record InternalTelemetryResponse(
            String service,
            String status,
            DatabaseTelemetry database,
            CacheTelemetry cache
    ) {}

    public record DatabaseTelemetry(
            long totalSqlExecutions,
            long totalSqlTimeMicros,
            PrimaryTelemetry primary,
            ReplicaTelemetry replica
    ) {}

    public record PrimaryTelemetry(
            long sqlQueries,
            long sqlTimeMicros,
            Integer activeConnections,
            Integer idleConnections,
            Integer totalConnections,
            Integer waitingThreads
    ) {}

    public record ReplicaTelemetry(
            boolean configured,
            Boolean healthy,
            Long lagSeconds,
            Long sqlQueries,
            Long sqlTimeMicros,
            Integer activeConnections,
            Integer idleConnections,
            Integer totalConnections,
            Integer waitingThreads
    ) {}

    public record CacheTelemetry(
            long hits,
            long misses,
            long evictions,
            long estimatedSize,
            double hitRate
    ) {}
}
