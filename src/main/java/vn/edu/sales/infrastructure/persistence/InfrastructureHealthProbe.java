package vn.edu.sales.infrastructure.persistence;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ResilienceTelemetryPort;
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;
import vn.edu.sales.application.port.out.SystemHealthPort;

import javax.sql.DataSource;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Role-Aware Liveness and Readiness Health Probe (Phase 3.9 - Section XII).
 *
 * Guarantees:
 *   1. `checkLiveness()`: Pure JVM process liveness — NEVER queries MySQL, RabbitMQ, or Object Storage!
 *   2. `checkReadiness()`: Bounded, lightweight `SELECT 1` probe (2s query timeout; NEVER `SELECT COUNT(*)`)
 *      and dependency evaluation tailored to the process role (`API` vs `JOB_WORKER`).
 *   3. Optional/supplementary degradation (Email provider, Shipping provider, Replica DB, or RabbitMQ while
 *      Transactional Outbox backlog is within safe capacity) reports `READY_DEGRADED` (`200 OK`) for `API`
 *      rather than taking down the entire storefront.
 */
@Component
public class InfrastructureHealthProbe implements SystemHealthPort {
    private final DataSource dataSource;
    private final RuntimeTelemetryPort runtimeTelemetry;
    private final MessagingOperationsPort messaging;
    private final ObjectStoragePort objectStorage;
    private final ResilienceTelemetryPort resilience;
    private final String instanceId;
    private final boolean brokerEnabled;
    private final boolean workerEnabled;
    private final boolean outboxPollingEnabled;
    private final String storageMode;
    private final long maxSafeOutboxBacklog;

    @Autowired
    public InfrastructureHealthProbe(
            DataSource dataSource,
            @Autowired(required = false) RuntimeTelemetryPort runtimeTelemetry,
            @Autowired(required = false) MessagingOperationsPort messaging,
            @Autowired(required = false) ObjectStoragePort objectStorage,
            @Autowired(required = false) ResilienceTelemetryPort resilience,
            @Value("${app.instance.id:}") String configuredInstanceId,
            @Value("${app.messaging.enabled:false}") boolean brokerEnabled,
            @Value("${app.jobs.worker-enabled:true}") boolean workerEnabled,
            @Value("${app.messaging.outbox-polling-enabled:true}") boolean outboxPollingEnabled,
            @Value("${app.storage.mode:memory}") String storageMode,
            @Value("${app.health.max-safe-outbox-backlog:5000}") long maxSafeOutboxBacklog
    ) {
        this.dataSource = dataSource;
        this.runtimeTelemetry = runtimeTelemetry;
        this.messaging = messaging;
        this.objectStorage = objectStorage;
        this.resilience = resilience;
        this.instanceId = (configuredInstanceId == null || configuredInstanceId.isBlank())
                ? "api-default"
                : configuredInstanceId.trim();
        this.brokerEnabled = brokerEnabled;
        this.workerEnabled = workerEnabled;
        this.outboxPollingEnabled = outboxPollingEnabled;
        this.storageMode = storageMode != null ? storageMode.trim() : "memory";
        this.maxSafeOutboxBacklog = Math.max(10L, maxSafeOutboxBacklog);
    }

    public String resolveProcessRole() {
        // Dedicated worker containers set APP_JOBS_WORKER_ENABLED=true and RABBITMQ_OUTBOX_POLLING_ENABLED=false
        if (brokerEnabled && workerEnabled && !outboxPollingEnabled) {
            return "JOB_WORKER";
        }
        return "API";
    }

    @Override
    public LivenessReport checkLiveness() {
        long uptimeSec = ManagementFactory.getRuntimeMXBean().getUptime() / 1000L;
        return new LivenessReport(
                "single-store-service",
                "LIVE",
                resolveProcessRole(),
                instanceId,
                uptimeSec
        );
    }

    @Override
    public ReadinessReport checkReadiness() {
        String role = resolveProcessRole();
        Map<String, String> deps = new LinkedHashMap<>();

        boolean primaryUp = probePrimaryDb();
        deps.put("PRIMARY_DB", primaryUp ? "UP" : "DOWN");

        // Replica DB status (never mandatory for write/strong-consistency API survival)
        if (runtimeTelemetry != null && runtimeTelemetry.snapshot().clusterConfigured()) {
            Boolean repHealthy = runtimeTelemetry.snapshot().replicaHealthy();
            deps.put("REPLICA_DB", Boolean.TRUE.equals(repHealthy) ? "UP" : "DEGRADED");
        } else {
            deps.put("REPLICA_DB", "NOT_CONFIGURED");
        }

        // RabbitMQ & Outbox backlog status
        boolean rabbitUp = true;
        long outboxPending = 0L;
        if (brokerEnabled && messaging != null) {
            MessagingOperationsPort.MessagingTelemetrySnapshot ms = messaging.snapshot();
            rabbitUp = Boolean.TRUE.equals(ms.brokerReachable());
            outboxPending = ms.outboxPending();
            deps.put("RABBITMQ", rabbitUp ? "UP" : "DOWN");
        } else {
            deps.put("RABBITMQ", "NOT_CONFIGURED");
        }

        // Object Storage status
        boolean s3Configured = "s3".equalsIgnoreCase(storageMode);
        boolean storageUp = objectStorage == null || objectStorage.isHealthy();
        if (s3Configured) {
            deps.put("OBJECT_STORAGE", storageUp ? "UP" : "DOWN");
        } else {
            deps.put("OBJECT_STORAGE", "IN_MEMORY");
        }

        // External Providers (reported from CircuitBreaker state; never take down core API when degraded!)
        if (resilience != null) {
            deps.put("SHIPPING_PROVIDER", resilience.isProviderDegraded("shippingProvider") ? "DEGRADED" : "UP");
            deps.put("PAYMENT_PROVIDER", resilience.isProviderDegraded("paymentProvider") ? "DEGRADED" : "UP");
            deps.put("EMAIL_PROVIDER", resilience.isProviderDegraded("emailProvider") ? "DEGRADED" : "UP");
        }

        boolean ready;
        if ("JOB_WORKER".equals(role)) {
            ready = primaryUp && rabbitUp && (!s3Configured || storageUp);
        } else {
            // API role: Primary DB is mandatory; if RabbitMQ is down, API remains ready via Transactional Outbox
            // as long as outbox backlog stays within safe capacity (`maxSafeOutboxBacklog`).
            boolean outboxWithinSafeCap = rabbitUp || (outboxPending < maxSafeOutboxBacklog);
            ready = primaryUp && outboxWithinSafeCap;
        }

        boolean anyDegradedOrDown = deps.values().stream()
                .anyMatch(v -> "DOWN".equals(v) || "DEGRADED".equals(v));
        String overallStatus = !ready ? "NOT_READY" : (anyDegradedOrDown ? "READY_DEGRADED" : "READY");

        return new ReadinessReport(
                "single-store-service",
                overallStatus,
                ready,
                role,
                instanceId,
                Collections.unmodifiableMap(deps)
        );
    }

    private boolean probePrimaryDb() {
        try {
            return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement("SELECT 1")) {
                    ps.setQueryTimeout(2);
                    return ps.execute();
                } catch (Exception ex) {
                    return false;
                }
            });
        } catch (RuntimeException ex) {
            return false;
        }
    }
}
