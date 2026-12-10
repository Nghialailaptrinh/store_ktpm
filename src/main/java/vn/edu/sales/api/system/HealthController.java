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
 * Process readiness and canonical runtime telemetry headers (F05):
 * - Gatekeeper strips X-* telemetry headers on public edge requests.
 * - Observability Sidecar (shared loopback) and benchmark runners read this exact contract.
 */
@RestController
public class HealthController {
    private final ProductReadCache productCache;
    private final RuntimeTelemetryPort telemetry;

    public HealthController() {
        this(null, null);
    }

    @Autowired
    public HealthController(
            @Autowired(required = false) ProductReadCache productCache,
            @Autowired(required = false) RuntimeTelemetryPort telemetry
    ) {
        this.productCache = productCache;
        this.telemetry = telemetry;
    }

    @GetMapping("/api/health")
    public ResponseEntity<HealthResponse> health() {
        HttpHeaders headers = new HttpHeaders();
        if (productCache != null) {
            ProductReadCache.CacheStats stats = productCache.stats();
            headers.set("X-Cache-Hits", String.valueOf(stats.hitCount()));
            headers.set("X-Cache-Misses", String.valueOf(stats.missCount()));
            headers.set("X-Cache-Evictions", String.valueOf(stats.evictionCount()));
            headers.set("X-Cache-Hit-Rate", String.format(Locale.ROOT, "%.4f", stats.hitRate()));
        }
        if (telemetry != null) {
            RuntimeTelemetryPort.Snapshot snap = telemetry.snapshot();
            headers.set("X-Sql-Queries", String.valueOf(snap.sqlQueryCount()));
            headers.set("X-Sql-Time-Us", String.valueOf(snap.sqlTotalTimeMicros()));
            headers.set("X-Primary-Sql-Queries", String.valueOf(snap.primarySqlQueryCount()));
            headers.set("X-Primary-Sql-Time-Us", String.valueOf(snap.primarySqlTotalTimeMicros()));
            headers.set("X-Replica-Sql-Queries", String.valueOf(snap.replicaSqlQueryCount()));
            headers.set("X-Replica-Sql-Time-Us", String.valueOf(snap.replicaSqlTotalTimeMicros()));
            headers.set("X-Pool-Active", String.valueOf(snap.poolActive()));
            headers.set("X-Pool-Idle", String.valueOf(snap.poolIdle()));
            headers.set("X-Pool-Total", String.valueOf(snap.poolTotal()));
            headers.set("X-Pool-Waiting", String.valueOf(snap.poolWaiting()));
            headers.set("X-Cluster-Enabled", String.valueOf(snap.clusterConfigured()));
            if (snap.clusterConfigured()) {
                headers.set("X-Replica-Pool-Active", String.valueOf(snap.replicaPoolActive()));
                headers.set("X-Replica-Pool-Idle", String.valueOf(snap.replicaPoolIdle()));
                headers.set("X-Replica-Pool-Total", String.valueOf(snap.replicaPoolTotal()));
                headers.set("X-Replica-Pool-Waiting", String.valueOf(snap.replicaPoolWaiting()));
                if (snap.replicaHealthy() != null) {
                    headers.set("X-Replica-Healthy", String.valueOf(snap.replicaHealthy()));
                }
                if (snap.replicaLagSeconds() != null) {
                    headers.set("X-Replica-Lag-Sec", String.valueOf(snap.replicaLagSeconds()));
                }
            }
        }
        return ResponseEntity.ok()
                .headers(headers)
                .body(new HealthResponse("single-store-service", "UP", "base"));
    }

    public record HealthResponse(String service, String status, String stage) {}
}
