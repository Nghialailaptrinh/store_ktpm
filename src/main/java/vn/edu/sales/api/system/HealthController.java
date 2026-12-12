package vn.edu.sales.api.system;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.ResilienceTelemetryPort;
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;
import vn.edu.sales.application.port.out.SystemHealthPort;
import vn.edu.sales.application.port.out.ThrottlingTelemetryPort;
import vn.edu.sales.application.service.BackgroundJobService;

import java.util.Locale;
import java.util.Map;

/**
 * Public Health, Process Liveness, Role-Aware Readiness, and Internal Sidecar Telemetry (H05 & Phase 3.9):
 * - `/api/health`: public minimal health probe (zero internal telemetry headers or topology secrets).
 * - `/api/internal/health/live`: process-only liveness probe (zero DB, broker, or storage calls).
 * - `/api/internal/health/ready`: role-aware readiness probe (`200` when READY/READY_DEGRADED, `503` when NOT_READY).
 * - `/api/internal/telemetry`: internal Sidecar observability contract (blocked at public Gatekeeper).
 */
@RestController
public class HealthController {
    private final ProductReadCache productCache;
    private final RuntimeTelemetryPort telemetry;
    private final SystemHealthPort systemHealth;
    private final MessagingOperationsPort messaging;
    private final BackgroundJobService jobService;
    private final ResilienceTelemetryPort resilience;
    private final ObjectStoragePort objectStorage;
    private final ThrottlingTelemetryPort throttling;
    private final String instanceId;
    private final String storageMode;

    @Autowired
    public HealthController(
            @Autowired(required = false) ProductReadCache productCache,
            @Autowired(required = false) RuntimeTelemetryPort telemetry,
            @Autowired(required = false) SystemHealthPort systemHealth,
            @Autowired(required = false) MessagingOperationsPort messaging,
            @Autowired(required = false) BackgroundJobService jobService,
            @Autowired(required = false) ResilienceTelemetryPort resilience,
            @Autowired(required = false) ObjectStoragePort objectStorage,
            @Autowired(required = false) ThrottlingTelemetryPort throttling,
            @Value("${app.instance.id:}") String instanceId,
            @Value("${app.storage.mode:memory}") String storageMode
    ) {
        this.productCache = productCache;
        this.telemetry = telemetry;
        this.systemHealth = systemHealth;
        this.messaging = messaging;
        this.jobService = jobService;
        this.resilience = resilience;
        this.objectStorage = objectStorage;
        this.throttling = throttling;
        this.instanceId = instanceId != null ? instanceId.trim() : "";
        this.storageMode = storageMode != null ? storageMode.trim() : "memory";
    }

    @GetMapping("/api/health")
    public HealthResponse health() {
        return new HealthResponse("single-store-service", "UP", "base");
    }

    @GetMapping("/api/internal/health/live")
    public SystemHealthPort.LivenessReport liveness() {
        if (systemHealth != null) {
            return systemHealth.checkLiveness();
        }
        return new SystemHealthPort.LivenessReport("single-store-service", "LIVE", "API", "api-default", 0L);
    }

    @GetMapping("/api/internal/health/ready")
    public ResponseEntity<SystemHealthPort.ReadinessReport> readiness() {
        if (systemHealth == null) {
            return ResponseEntity.ok(new SystemHealthPort.ReadinessReport(
                    "single-store-service", "READY", true, "API", "api-default", Map.of()
            ));
        }
        SystemHealthPort.ReadinessReport report = systemHealth.checkReadiness();
        HttpStatus status = report.ready() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(report);
    }

    @GetMapping("/api/internal/telemetry")
    public ResponseEntity<InternalTelemetryResponse> internalTelemetry() {
        HttpHeaders headers = new HttpHeaders();
        if (!instanceId.isEmpty()) {
            headers.set("X-Instance-Id", instanceId);
        }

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

        // Phase 3.9 expanded messaging, jobs, resilience, storage, and throttling headers (emit ONLY when measured!)
        if (messaging != null) {
            MessagingOperationsPort.MessagingTelemetrySnapshot ms = messaging.snapshot();
            headers.set("X-Outbox-Pending", String.valueOf(ms.outboxPending()));
            headers.set("X-Outbox-Publish-Failures", String.valueOf(ms.outboxPublishFailureCount()));
            headers.set("X-Consumer-Processed", String.valueOf(ms.consumerProcessedCount()));
            headers.set("X-Consumer-Failures", String.valueOf(ms.consumerFailureCount()));
            if (ms.queueDepths() != null) {
                long qTotal = ms.queueDepths().values().stream().mapToLong(Long::longValue).sum();
                headers.set("X-Event-Queue-Depth", String.valueOf(qTotal));
            }
            if (ms.dlqDepths() != null) {
                long dlqTotal = ms.dlqDepths().values().stream().mapToLong(Long::longValue).sum();
                headers.set("X-Dlq-Count", String.valueOf(dlqTotal));
            } else if (!ms.brokerEnabled()) {
                // Broker disabled -> omit X-Event-Queue-Depth and X-Dlq-Count so Sidecar records None/null, not fake 0!
            }
        }

        if (jobService != null) {
            BackgroundJobService.JobQueueTelemetryView jt = jobService.internalQueueTelemetry();
            headers.set("X-Jobs-Completed", String.valueOf(jt.jobsCompletedCount()));
            headers.set("X-Jobs-Failed", String.valueOf(jt.jobsFailedCount()));
            if (jt.oldestQueuedJobAgeMs() != null) {
                headers.set("X-Job-Oldest-Age-Ms", String.valueOf(jt.oldestQueuedJobAgeMs()));
            }
            if (jt.queueDepths() != null) {
                long jqTotal = jt.queueDepths().values().stream().mapToLong(Long::longValue).sum();
                headers.set("X-Job-Queue-Depth", String.valueOf(jqTotal));
            }
        }

        if (resilience != null) {
            Map<String, ResilienceTelemetryPort.ProviderResilienceSnapshot> rs = resilience.snapshots();
            ResilienceTelemetryPort.ProviderResilienceSnapshot ship = rs.get("shippingProvider");
            ResilienceTelemetryPort.ProviderResilienceSnapshot pay = rs.get("paymentProvider");
            ResilienceTelemetryPort.ProviderResilienceSnapshot em = rs.get("emailProvider");
            if (ship != null) {
                headers.set("X-Cb-Shipping-State", ship.circuitBreakerState());
                if (ship.lastCallLatencyMs() != null) {
                    headers.set("X-Shipping-Latency-Ms", String.valueOf(ship.lastCallLatencyMs()));
                }
            }
            if (pay != null) {
                headers.set("X-Cb-Payment-State", pay.circuitBreakerState());
                if (pay.lastCallLatencyMs() != null) {
                    headers.set("X-Payment-Latency-Ms", String.valueOf(pay.lastCallLatencyMs()));
                }
            }
            if (em != null) {
                headers.set("X-Cb-Email-State", em.circuitBreakerState());
            }
            long totalBhRej = rs.values().stream().mapToLong(ResilienceTelemetryPort.ProviderResilienceSnapshot::bulkheadRejectedCount).sum();
            long totalRetries = rs.values().stream().mapToLong(ResilienceTelemetryPort.ProviderResilienceSnapshot::retryAttemptsCount).sum();
            headers.set("X-Bulkhead-Rejected", String.valueOf(totalBhRej));
            headers.set("X-Retry-Attempts", String.valueOf(totalRetries));
        }

        if (objectStorage != null && "s3".equalsIgnoreCase(storageMode)) {
            headers.set("X-Storage-Healthy", String.valueOf(objectStorage.isHealthy()));
        }

        if (throttling != null) {
            ThrottlingTelemetryPort.ThrottlingSnapshot ts = throttling.snapshot();
            headers.set("X-Throttling-State", ts.state());
            headers.set("X-Throttling-Shed", String.valueOf(ts.shedNonEssentialCount()));
        }

        return ResponseEntity.ok()
                .headers(headers)
                .body(new InternalTelemetryResponse(
                        "single-store-service",
                        "UP",
                        instanceId.isEmpty() ? null : instanceId,
                        dbBody,
                        cacheBody
                ));
    }

    public record HealthResponse(String service, String status, String stage) {}

    public record InternalTelemetryResponse(
            String service,
            String status,
            String instanceId,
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
