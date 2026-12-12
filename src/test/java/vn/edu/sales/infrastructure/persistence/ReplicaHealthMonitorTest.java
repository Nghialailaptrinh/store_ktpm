package vn.edu.sales.infrastructure.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import vn.edu.sales.domain.exception.BusinessConflictException;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Deterministic unit & regression tests for ReplicaHealthMonitor (H02 & H03).
 */
class ReplicaHealthMonitorTest {

    private static final class SimulatedMySqlReplica {
        final AtomicBoolean connectionFails = new AtomicBoolean(false);
        final AtomicBoolean schemaMissing = new AtomicBoolean(false);
        final AtomicBoolean readOnlyEnabled = new AtomicBoolean(true);
        final AtomicBoolean superReadOnlyEnabled = new AtomicBoolean(true);
        final AtomicBoolean showReplicaStatusPrivilegeDenied = new AtomicBoolean(false);
        final AtomicReference<String> ioRunning = new AtomicReference<>("Yes");
        final AtomicReference<String> sqlRunning = new AtomicReference<>("Yes");
        final AtomicInteger lastIoErrno = new AtomicInteger(0);
        final AtomicInteger lastSqlErrno = new AtomicInteger(0);
        final AtomicLong secondsBehindSource = new AtomicLong(0L);
        final AtomicBoolean lagIsNull = new AtomicBoolean(false);
        final AtomicInteger selectCountStarCalls = new AtomicInteger(0);
        final AtomicInteger selectLimitOneCalls = new AtomicInteger(0);

        DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(),
                    new Class<?>[]{DataSource.class},
                    (proxy, method, args) -> {
                        if ("getConnection".equals(method.getName())) {
                            if (connectionFails.get()) {
                                throw new SQLTransientConnectionException("Replica connection refused", "08001");
                            }
                            return connectionProxy();
                        }
                        if ("unwrap".equals(method.getName())) {
                            return null;
                        }
                        if ("isWrapperFor".equals(method.getName())) {
                            return false;
                        }
                        return null;
                    }
            );
        }

        private Connection connectionProxy() {
            DatabaseMetaData meta = (DatabaseMetaData) Proxy.newProxyInstance(
                    DatabaseMetaData.class.getClassLoader(),
                    new Class<?>[]{DatabaseMetaData.class},
                    (p, m, a) -> "getDatabaseProductName".equals(m.getName()) ? "MySQL" : null
            );
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        return switch (method.getName()) {
                            case "getMetaData" -> meta;
                            case "close" -> null;
                            case "isClosed" -> false;
                            case "prepareStatement" -> statementFor((String) args[0]);
                            default -> null;
                        };
                    }
            );
        }

        private PreparedStatement statementFor(String sql) {
            return (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class},
                    (proxy, method, args) -> {
                        if ("setQueryTimeout".equals(method.getName()) || "close".equals(method.getName())) {
                            return null;
                        }
                        if (!"executeQuery".equals(method.getName())) {
                            return null;
                        }
                        if (sql.contains("COUNT(*)")) {
                            selectCountStarCalls.incrementAndGet();
                        }
                        if ("SELECT id FROM products LIMIT 1".equals(sql)) {
                            selectLimitOneCalls.incrementAndGet();
                            if (schemaMissing.get()) {
                                throw new SQLException("Table 'products' doesn't exist", "42S02", 1146);
                            }
                            // Simulate empty table (rs.next() == false) -> must still pass schema readiness!
                            return emptyResultSet();
                        }
                        if (sql.startsWith("SELECT @@GLOBAL.read_only")) {
                            AtomicBoolean consumed = new AtomicBoolean(false);
                            return (ResultSet) Proxy.newProxyInstance(
                                    ResultSet.class.getClassLoader(),
                                    new Class<?>[]{ResultSet.class},
                                    (rp, rm, ra) -> switch (rm.getName()) {
                                        case "next" -> consumed.compareAndSet(false, true);
                                        case "getInt" -> ((int) ra[0] == 1)
                                                ? (readOnlyEnabled.get() ? 1 : 0)
                                                : (superReadOnlyEnabled.get() ? 1 : 0);
                                        case "close" -> null;
                                        default -> null;
                                    }
                            );
                        }
                        if ("SHOW REPLICA STATUS".equals(sql)) {
                            if (showReplicaStatusPrivilegeDenied.get()) {
                                throw new SQLException("Access denied; you need REPLICATION CLIENT privilege", "42000", 1227);
                            }
                            AtomicBoolean consumed = new AtomicBoolean(false);
                            AtomicBoolean lastWasNull = new AtomicBoolean(false);
                            return (ResultSet) Proxy.newProxyInstance(
                                    ResultSet.class.getClassLoader(),
                                    new Class<?>[]{ResultSet.class},
                                    (rp, rm, ra) -> switch (rm.getName()) {
                                        case "next" -> consumed.compareAndSet(false, true);
                                        case "getString" -> switch ((String) ra[0]) {
                                            case "Replica_IO_Running" -> ioRunning.get();
                                            case "Replica_SQL_Running" -> sqlRunning.get();
                                            default -> null;
                                        };
                                        case "getInt" -> switch ((String) ra[0]) {
                                            case "Last_IO_Errno" -> lastIoErrno.get();
                                            case "Last_SQL_Errno" -> lastSqlErrno.get();
                                            default -> 0;
                                        };
                                        case "getLong" -> {
                                            if ("Seconds_Behind_Source".equals(ra[0])) {
                                                if (lagIsNull.get()) {
                                                    lastWasNull.set(true);
                                                    yield 0L;
                                                }
                                                lastWasNull.set(false);
                                                yield secondsBehindSource.get();
                                            }
                                            yield 0L;
                                        }
                                        case "wasNull" -> lastWasNull.get();
                                        case "close" -> null;
                                        default -> null;
                                    }
                            );
                        }
                        throw new SQLException("Unexpected SQL in probe: " + sql);
                    }
            );
        }

        private static ResultSet emptyResultSet() {
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    (rp, rm, ra) -> "next".equals(rm.getName()) ? false : null
            );
        }
    }

    @Test
    void stoppedIoOrSqlThreadIsNeverOverwrittenToHealthyAndUsesLightweightLimit1Probe() {
        SimulatedMySqlReplica sim = new SimulatedMySqlReplica();
        try (ReplicaHealthMonitor monitor = new ReplicaHealthMonitor(sim.dataSource(), 10L, 0L, true)) {
            assertThat(monitor.isReplicaHealthy()).isTrue();
            assertThat(monitor.replicaLagSeconds()).isEqualTo(0L);
            assertThat(sim.selectCountStarCalls.get()).isZero();
            assertThat(sim.selectLimitOneCalls.get()).isEqualTo(1);

            // H02 regression: Replica_SQL_Running stops -> probeNow() MUST publish false (never overwritten to true!)
            sim.sqlRunning.set("No");
            assertThat(monitor.probeNow()).isFalse();
            assertThat(monitor.isReplicaHealthy()).isFalse();

            // Replica_IO_Running stops -> must remain unhealthy
            sim.sqlRunning.set("Yes");
            sim.ioRunning.set("Connecting");
            assertThat(monitor.probeNow()).isFalse();
            assertThat(monitor.isReplicaHealthy()).isFalse();

            // Recovery -> returns to healthy
            sim.ioRunning.set("Yes");
            sim.secondsBehindSource.set(3L);
            assertThat(monitor.probeNow()).isTrue();
            assertThat(monitor.isReplicaHealthy()).isTrue();
            assertThat(monitor.replicaLagSeconds()).isEqualTo(3L);
        }
    }

    @Test
    void missingReplicationPrivilegeSuperReadOnlyDisableLagExceedanceOrMissingSchemaMarksUnhealthy() {
        SimulatedMySqlReplica sim = new SimulatedMySqlReplica();
        try (ReplicaHealthMonitor monitor = new ReplicaHealthMonitor(sim.dataSource(), 5L, 0L, true)) {
            assertThat(monitor.isReplicaHealthy()).isTrue();

            // H02.4.4: Missing REPLICATION CLIENT privilege MUST NOT catch-and-default-healthy!
            sim.showReplicaStatusPrivilegeDenied.set(true);
            assertThat(monitor.probeNow()).isFalse();
            assertThat(monitor.isReplicaHealthy()).isFalse();
            assertThat(monitor.replicaLagSeconds()).isNull();
            sim.showReplicaStatusPrivilegeDenied.set(false);

            // Lag > maxLagSeconds (12s > 5s) -> ineligible for eventual reads
            sim.secondsBehindSource.set(12L);
            assertThat(monitor.probeNow()).isFalse();
            assertThat(monitor.isReplicaHealthy()).isFalse();
            sim.secondsBehindSource.set(2L);
            assertThat(monitor.probeNow()).isTrue();

            // super_read_only=0 -> ineligible
            sim.superReadOnlyEnabled.set(false);
            assertThat(monitor.probeNow()).isFalse();
            sim.superReadOnlyEnabled.set(true);
            assertThat(monitor.probeNow()).isTrue();

            // Missing schema -> ineligible
            sim.schemaMissing.set(true);
            assertThat(monitor.probeNow()).isFalse();
        }
    }

    @Test
    void fallbackOnlyCatchesConnectionAvailabilityFailuresAndPropagatesProgrammingSqlOrBusinessErrors() {
        SimulatedMySqlReplica sim = new SimulatedMySqlReplica();
        try (ReplicaHealthMonitor monitor = new ReplicaHealthMonitor(sim.dataSource(), 10L, 0L, true)) {
            assertThat(monitor.isReplicaHealthy()).isTrue();

            // 1. Replica connection failure -> marks replica unhealthy, clears ThreadLocal, and retries once on Primary
            AtomicInteger connAttempts = new AtomicInteger();
            String fallbackResult = monitor.executeEventualRead(() -> {
                if (connAttempts.incrementAndGet() == 1) {
                    assertThat(ReadWriteRoutingDataSource.currentConsistency())
                            .isEqualTo(ReadWriteRoutingDataSource.Consistency.EVENTUAL);
                    throw new CannotGetJdbcConnectionException("Replica socket closed",
                            new SQLTransientConnectionException("Pool timeout", "08006"));
                }
                assertThat(ReadWriteRoutingDataSource.currentConsistency())
                        .isEqualTo(ReadWriteRoutingDataSource.Consistency.STRONG);
                return "PRIMARY_FALLBACK_OK";
            });
            assertThat(fallbackResult).isEqualTo("PRIMARY_FALLBACK_OK");
            assertThat(connAttempts.get()).isEqualTo(2);
            assertThat(monitor.isReplicaHealthy()).isFalse();
            assertThat(ReadWriteRoutingDataSource.currentConsistency())
                    .isEqualTo(ReadWriteRoutingDataSource.Consistency.STRONG);

            // Restore healthy replica
            assertThat(monitor.probeNow()).isTrue();

            // 2. Bad SQL grammar -> MUST propagate immediately without marking replica unhealthy or retrying!
            AtomicInteger badSqlCalls = new AtomicInteger();
            assertThatThrownBy(() -> monitor.executeEventualRead(() -> {
                badSqlCalls.incrementAndGet();
                throw new BadSqlGrammarException("test", "SELECT bad_col FROM products",
                        new SQLException("Unknown column", "42S22"));
            })).isInstanceOf(BadSqlGrammarException.class);
            assertThat(badSqlCalls.get()).isEqualTo(1);
            assertThat(monitor.isReplicaHealthy()).isTrue();
            assertThat(ReadWriteRoutingDataSource.currentConsistency())
                    .isEqualTo(ReadWriteRoutingDataSource.Consistency.STRONG);

            // 3. Programming error (NullPointerException / IllegalArgumentException) -> MUST propagate immediately!
            AtomicInteger npeCalls = new AtomicInteger();
            assertThatThrownBy(() -> monitor.executeEventualRead(() -> {
                npeCalls.incrementAndGet();
                throw new NullPointerException("mapper bug");
            })).isInstanceOf(NullPointerException.class);
            assertThat(npeCalls.get()).isEqualTo(1);
            assertThat(monitor.isReplicaHealthy()).isTrue();

            // 4. Domain/business exception -> MUST propagate without marking replica unhealthy!
            AtomicInteger domainCalls = new AtomicInteger();
            assertThatThrownBy(() -> monitor.executeEventualRead(() -> {
                domainCalls.incrementAndGet();
                throw new BusinessConflictException("conflict");
            })).isInstanceOf(BusinessConflictException.class);
            assertThat(domainCalls.get()).isEqualTo(1);
            assertThat(monitor.isReplicaHealthy()).isTrue();
        }
    }
}
