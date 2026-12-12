package vn.edu.sales.infrastructure.persistence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.dao.NonTransientDataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.IdempotencyConflictException;
import vn.edu.sales.domain.exception.InvalidCredentialsException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;

import javax.sql.DataSource;
import java.io.EOFException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Tracks Read Replica health, replication status, read-only flags, and lag from a single
 * decision point, and executes eventual-consistency reads with narrow availability-only
 * fail-safe fallback to Primary (H02, H03, H07).
 *
 * Never used for writes: if Primary fails, writes fail closed and never touch Replica.
 */
public class ReplicaHealthMonitor implements DisposableBean, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ReplicaHealthMonitor.class);
    private static final long DEFAULT_PROBE_INTERVAL_MILLIS = 5_000L;
    private static final long DEFAULT_MAX_LAG_SECONDS = 10L;

    public record ReplicaProbeResult(
            boolean reachable,
            boolean schemaReady,
            boolean replicationRequired,
            boolean ioRunning,
            boolean sqlRunning,
            boolean noReplicationError,
            boolean readOnly,
            Long lagSeconds,
            String failureReason
    ) {
        public boolean isEligible(long maxLagSeconds) {
            if (!reachable || !schemaReady) {
                return false;
            }
            if (!replicationRequired) {
                return true;
            }
            if (!ioRunning || !sqlRunning || !noReplicationError || !readOnly) {
                return false;
            }
            return lagSeconds != null && lagSeconds >= 0L && lagSeconds <= maxLagSeconds;
        }

        public static ReplicaProbeResult unconfigured() {
            return new ReplicaProbeResult(false, false, false, false, false, false, false, null, "unconfigured");
        }
    }

    private record PublishedState(boolean healthy, Long lagSeconds, ReplicaProbeResult lastProbe) {
    }

    private final DataSource replicaDataSource;
    private final long maxLagSeconds;
    private final Boolean forceReplicationRequired;
    private final ScheduledExecutorService scheduler;
    private final AtomicReference<PublishedState> state = new AtomicReference<>(
            new PublishedState(false, null, ReplicaProbeResult.unconfigured())
    );

    public ReplicaHealthMonitor(DataSource replicaDataSource) {
        this(replicaDataSource, DEFAULT_MAX_LAG_SECONDS, DEFAULT_PROBE_INTERVAL_MILLIS, null);
    }

    public ReplicaHealthMonitor(
            DataSource replicaDataSource,
            long maxLagSeconds,
            long probeIntervalMillis,
            Boolean forceReplicationRequired
    ) {
        this.replicaDataSource = replicaDataSource;
        this.maxLagSeconds = Math.max(0L, maxLagSeconds);
        this.forceReplicationRequired = forceReplicationRequired;
        if (replicaDataSource != null) {
            probeNow();
            if (probeIntervalMillis > 0L) {
                this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "replica-health-probe");
                    t.setDaemon(true);
                    return t;
                });
                this.scheduler.scheduleWithFixedDelay(
                        this::safeScheduledProbe,
                        probeIntervalMillis,
                        probeIntervalMillis,
                        TimeUnit.MILLISECONDS
                );
            } else {
                this.scheduler = null;
            }
        } else {
            this.scheduler = null;
        }
    }

    private void safeScheduledProbe() {
        try {
            probeNow();
        } catch (RuntimeException ex) {
            log.warn("Background replica health probe threw unexpected error", ex);
        }
    }

    public boolean isClusterConfigured() {
        return replicaDataSource != null;
    }

    /**
     * Non-blocking O(1) read of the latest published replica readiness decision.
     * Background scheduler refreshes the state asynchronously so business requests never block on health SQL.
     */
    public boolean isReplicaHealthy() {
        return replicaDataSource != null && state.get().healthy();
    }

    public Long replicaLagSeconds() {
        if (replicaDataSource == null) {
            return null;
        }
        return state.get().lagSeconds();
    }

    public ReplicaProbeResult lastProbeResult() {
        return state.get().lastProbe();
    }

    public void markReplicaFailure(Throwable cause) {
        PublishedState prev = state.getAndUpdate(curr -> new PublishedState(
                false,
                null,
                new ReplicaProbeResult(
                        false,
                        curr.lastProbe().schemaReady(),
                        curr.lastProbe().replicationRequired(),
                        false,
                        false,
                        false,
                        curr.lastProbe().readOnly(),
                        null,
                        cause != null ? cause.getMessage() : "runtime_failure"
                )
        ));
        if (prev.healthy()) {
            log.warn("Read replica marked unhealthy; failing safe eligible eventual-consistency reads to Primary: {}",
                    cause != null ? cause.getMessage() : "unknown");
        }
    }

    /**
     * Single atomic decision point for replica health (H02):
     * 1. Connection check
     * 2. Lightweight schema probe (`SELECT id FROM products LIMIT 1`, succeeds even when table has 0 rows)
     * 3. Replication status (`SHOW REPLICA STATUS` - fail-closed on MySQL if privilege/rows missing or IO/SQL stopped)
     * 4. Global read-only flags (`@@GLOBAL.read_only = 1 AND @@GLOBAL.super_read_only = 1` on MySQL)
     * 5. Lag threshold (`Seconds_Behind_Source <= maxLagSeconds`)
     */
    public boolean probeNow() {
        if (replicaDataSource == null) {
            publish(ReplicaProbeResult.unconfigured());
            return false;
        }
        ReplicaProbeResult result = executeProbe();
        return publish(result);
    }

    boolean publish(ReplicaProbeResult result) {
        boolean eligible = result.isEligible(maxLagSeconds);
        PublishedState next = new PublishedState(eligible, result.lagSeconds(), result);
        state.set(next);
        return eligible;
    }

    private ReplicaProbeResult executeProbe() {
        try (Connection conn = replicaDataSource.getConnection()) {
            boolean isMySql = detectReplicationRequired(conn);

            // Lightweight O(1) schema readiness check (valid even when table is empty)
            try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM products LIMIT 1")) {
                ps.setQueryTimeout(2);
                try (ResultSet ignored = ps.executeQuery()) {
                    // Query execution without SQLException proves `products` table exists and is readable.
                }
            } catch (SQLException schemaEx) {
                return new ReplicaProbeResult(true, false, isMySql, false, false, false, false, null,
                        "schema_not_ready: " + schemaEx.getMessage());
            }

            if (!isMySql) {
                return new ReplicaProbeResult(true, true, false, true, true, true, true, null, null);
            }

            boolean readOnlyOk = probeMySqlReadOnlyFlags(conn);
            if (!readOnlyOk) {
                return new ReplicaProbeResult(true, true, true, false, false, false, false, null,
                        "replica_not_super_read_only");
            }

            return probeMySqlReplicationStatus(conn);
        } catch (SQLException connEx) {
            return new ReplicaProbeResult(false, false, true, false, false, false, false, null,
                    "connection_failed: " + connEx.getMessage());
        }
    }

    private boolean detectReplicationRequired(Connection conn) throws SQLException {
        if (forceReplicationRequired != null) {
            return forceReplicationRequired;
        }
        String product = conn.getMetaData().getDatabaseProductName();
        return product != null && product.toLowerCase(Locale.ROOT).contains("mysql");
    }

    private boolean probeMySqlReadOnlyFlags(Connection conn) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT @@GLOBAL.read_only, @@GLOBAL.super_read_only")) {
            ps.setQueryTimeout(2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                return rs.getInt(1) == 1 && rs.getInt(2) == 1;
            }
        } catch (SQLException ex) {
            return false;
        }
    }

    private ReplicaProbeResult probeMySqlReplicationStatus(Connection conn) {
        try (PreparedStatement ps = conn.prepareStatement("SHOW REPLICA STATUS")) {
            ps.setQueryTimeout(2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new ReplicaProbeResult(true, true, true, false, false, false, true, null,
                            "replica_status_empty");
                }
                boolean ioRunning = "Yes".equalsIgnoreCase(rs.getString("Replica_IO_Running"));
                boolean sqlRunning = "Yes".equalsIgnoreCase(rs.getString("Replica_SQL_Running"));
                int ioErrno = rs.getInt("Last_IO_Errno");
                int sqlErrno = rs.getInt("Last_SQL_Errno");
                boolean noError = (ioErrno == 0 && sqlErrno == 0);
                long rawLag = rs.getLong("Seconds_Behind_Source");
                Long lagSeconds = rs.wasNull() ? null : rawLag;

                String reason = null;
                if (!ioRunning || !sqlRunning) {
                    reason = "replication_threads_stopped(io=" + ioRunning + ",sql=" + sqlRunning + ")";
                } else if (!noError) {
                    reason = "replication_errno(io=" + ioErrno + ",sql=" + sqlErrno + ")";
                } else if (lagSeconds == null) {
                    reason = "replication_lag_unknown";
                } else if (lagSeconds > maxLagSeconds) {
                    reason = "replication_lag_exceeded(" + lagSeconds + "s > " + maxLagSeconds + "s)";
                }

                return new ReplicaProbeResult(true, true, true, ioRunning, sqlRunning, noError, true, lagSeconds, reason);
            }
        } catch (SQLException ex) {
            // Fail-closed: missing REPLICATION CLIENT privilege or broken replica status MUST NOT default to healthy!
            return new ReplicaProbeResult(true, true, true, false, false, false, true, null,
                    "replica_status_query_failed: " + ex.getMessage());
        }
    }

    /**
     * Executes an eventual-consistency read query targeting REPLICA when healthy,
     * falling back to PRIMARY strictly on replica connection/availability errors (H03).
     * Never retries inside an already-active outer transaction, and never catches programming,
     * validation, business, or bad-SQL-grammar errors.
     */
    public <T> T executeEventualRead(Supplier<T> readOperation) {
        boolean outerTxActive = TransactionSynchronizationManager.isActualTransactionActive();
        if (outerTxActive && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            // Inside an active write transaction: stay strictly on Primary without switching DataSource
            return readOperation.get();
        }
        if (!isReplicaHealthy()) {
            return readOperation.get();
        }
        try {
            return ReadWriteRoutingDataSource.withEventualConsistency(readOperation);
        } catch (RuntimeException ex) {
            if (!isReplicaAvailabilityException(ex)) {
                throw ex;
            }
            markReplicaFailure(ex);
            if (outerTxActive) {
                // Do not retry inside an already-bound outer transaction whose connection may be poisoned
                throw ex;
            }
            return readOperation.get();
        }
    }

    public static boolean isReplicaAvailabilityException(Throwable throwable) {
        if (throwable == null
                || throwable instanceof BusinessConflictException
                || throwable instanceof IdempotencyConflictException
                || throwable instanceof InvalidCredentialsException
                || throwable instanceof ResourceNotFoundException) {
            return false;
        }
        if (throwable instanceof InvalidDataAccessApiUsageException
                || throwable instanceof InvalidDataAccessResourceUsageException) {
            return false;
        }
        if (throwable instanceof IllegalArgumentException
                || throwable instanceof NullPointerException
                || throwable instanceof ClassCastException
                || throwable instanceof IndexOutOfBoundsException
                || throwable instanceof ArithmeticException) {
            return false;
        }

        Throwable cursor = throwable;
        for (int depth = 0; cursor != null && depth < 8; depth++) {
            if (cursor instanceof CannotGetJdbcConnectionException
                    || cursor instanceof DataAccessResourceFailureException
                    || cursor instanceof QueryTimeoutException
                    || cursor instanceof TransientDataAccessResourceException
                    || cursor instanceof SQLTransientConnectionException
                    || cursor instanceof SQLNonTransientConnectionException
                    || cursor instanceof SQLTimeoutException
                    || cursor instanceof ConnectException
                    || cursor instanceof SocketTimeoutException
                    || cursor instanceof SocketException
                    || cursor instanceof EOFException) {
                return true;
            }
            if (cursor instanceof SQLException sqlEx) {
                String sqlState = sqlEx.getSQLState();
                // SQLState class "08" = Connection Exception in ISO/ANSI SQL & MySQL Connector/J
                if (sqlState != null && sqlState.startsWith("08")) {
                    return true;
                }
            }
            if (cursor instanceof NonTransientDataAccessException
                    && !(cursor instanceof DataAccessResourceFailureException)) {
                return false;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
