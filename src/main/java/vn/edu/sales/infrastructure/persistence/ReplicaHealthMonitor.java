package vn.edu.sales.infrastructure.persistence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Tracks Read Replica health & schema readiness and executes eventual-consistency read operations
 * with explicit fail-safe fallback to Primary when Replica is down or still catching up (F03 & F04).
 *
 * Never used for writes: if Primary fails, writes fail closed and never touch Replica.
 */
public class ReplicaHealthMonitor {
    private static final Logger log = LoggerFactory.getLogger(ReplicaHealthMonitor.class);
    private static final long PROBE_INTERVAL_MILLIS = 5_000L;

    private final DataSource replicaDataSource;
    private final AtomicBoolean healthy = new AtomicBoolean(false);
    private final AtomicLong lastProbeTimeMillis = new AtomicLong(0L);
    private final AtomicLong lastKnownLagSeconds = new AtomicLong(-1L);

    public ReplicaHealthMonitor(DataSource replicaDataSource) {
        this.replicaDataSource = replicaDataSource;
        if (replicaDataSource != null) {
            probeNow();
        }
    }

    public boolean isClusterConfigured() {
        return replicaDataSource != null;
    }

    public boolean isReplicaHealthy() {
        if (replicaDataSource == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        long prev = lastProbeTimeMillis.get();
        if (now - prev >= PROBE_INTERVAL_MILLIS && lastProbeTimeMillis.compareAndSet(prev, now)) {
            probeNow();
        }
        return healthy.get();
    }

    public Long replicaLagSeconds() {
        if (replicaDataSource == null || !healthy.get()) {
            return null;
        }
        long lag = lastKnownLagSeconds.get();
        return lag >= 0 ? lag : null;
    }

    public void markReplicaFailure(Throwable cause) {
        if (healthy.compareAndSet(true, false)) {
            log.warn("Read replica marked unhealthy; failing safe eligible eventual-consistency reads to Primary: {}",
                    cause != null ? cause.getMessage() : "unknown");
        }
        lastProbeTimeMillis.set(System.currentTimeMillis());
    }

    public boolean probeNow() {
        if (replicaDataSource == null) {
            healthy.set(false);
            return false;
        }
        lastProbeTimeMillis.set(System.currentTimeMillis());
        try (Connection conn = replicaDataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM products")) {
            ps.setQueryTimeout(2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    healthy.set(false);
                    return false;
                }
            }
            updateReplicationLagIfSupported(conn);
            healthy.set(true);
            return true;
        } catch (Exception ex) {
            healthy.set(false);
            lastKnownLagSeconds.set(-1L);
            return false;
        }
    }

    private void updateReplicationLagIfSupported(Connection conn) {
        try (PreparedStatement ps = conn.prepareStatement("SHOW REPLICA STATUS");
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                String ioRunning = rs.getString("Replica_IO_Running");
                String sqlRunning = rs.getString("Replica_SQL_Running");
                if (!"Yes".equalsIgnoreCase(ioRunning) || !"Yes".equalsIgnoreCase(sqlRunning)) {
                    healthy.set(false);
                    lastKnownLagSeconds.set(-1L);
                    return;
                }
                long lag = rs.getLong("Seconds_Behind_Source");
                lastKnownLagSeconds.set(rs.wasNull() ? -1L : lag);
            }
        } catch (Exception ignored) {
            // Non-MySQL or non-SUPER user without REPLICATION CLIENT privilege: lag metric unavailable (null).
            lastKnownLagSeconds.set(-1L);
        }
    }

    /**
     * Executes an eventual-consistency read query targeting REPLICA when healthy,
     * with automatic fail-safe fallback to PRIMARY if REPLICA fails or is not yet ready.
     */
    public <T> T executeEventualRead(Supplier<T> readOperation) {
        if (!isReplicaHealthy()) {
            return readOperation.get();
        }
        try {
            return ReadWriteRoutingDataSource.withEventualConsistency(readOperation);
        } catch (RuntimeException ex) {
            markReplicaFailure(ex);
            // Fail-safe retry ONLY for side-effect-free eventual-consistency reads against Primary
            return readOperation.get();
        }
    }
}
