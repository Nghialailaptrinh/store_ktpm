package vn.edu.sales.infrastructure.persistence;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.concurrent.atomic.LongAdder;

/**
 * Instruments Primary and Replica HikariDataSources separately without double-counting
 * across LazyConnectionDataSourceProxy / ReadWriteRoutingDataSource (F05.3.2).
 */
public class DataSourceTelemetryRecorder implements RuntimeTelemetryPort {
    private final LongAdder primarySqlCount = new LongAdder();
    private final LongAdder primarySqlTimeMicros = new LongAdder();
    private final LongAdder replicaSqlCount = new LongAdder();
    private final LongAdder replicaSqlTimeMicros = new LongAdder();

    private volatile HikariDataSource primaryHikari;
    private volatile HikariDataSource replicaHikari;
    private volatile ReplicaHealthMonitor replicaMonitor;
    private volatile boolean clusterInstrumented = false;

    /** Called in single-DB mode by BeanPostProcessor. Skips wrapping if cluster pools are already wrapped. */
    public DataSource wrap(DataSource delegate) {
        if (clusterInstrumented || delegate instanceof LazyConnectionDataSourceProxy
                || delegate instanceof ReadWriteRoutingDataSource) {
            return delegate;
        }
        if (delegate instanceof HikariDataSource hikari) {
            this.primaryHikari = hikari;
        }
        return createProxy(delegate, primarySqlCount, primarySqlTimeMicros);
    }

    public DataSource wrapPrimary(HikariDataSource primary, ReplicaHealthMonitor monitor) {
        this.clusterInstrumented = true;
        this.primaryHikari = primary;
        this.replicaMonitor = monitor;
        return createProxy(primary, primarySqlCount, primarySqlTimeMicros);
    }

    public DataSource wrapReplica(HikariDataSource replica) {
        this.clusterInstrumented = true;
        this.replicaHikari = replica;
        return createProxy(replica, replicaSqlCount, replicaSqlTimeMicros);
    }

    private DataSource createProxy(DataSource delegate, LongAdder countAdder, LongAdder timeAdder) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = invokeUnwrapped(delegate, method, args);
                    if ("getConnection".equals(method.getName()) && result instanceof Connection conn) {
                        return wrapConnection(conn, countAdder, timeAdder);
                    }
                    return result;
                }
        );
    }

    private Connection wrapConnection(Connection delegate, LongAdder countAdder, LongAdder timeAdder) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    Object result = invokeUnwrapped(delegate, method, args);
                    String name = method.getName();
                    if ("prepareStatement".equals(name) && result instanceof PreparedStatement ps) {
                        return wrapStatement(ps, PreparedStatement.class, countAdder, timeAdder);
                    }
                    if ("createStatement".equals(name) && result instanceof Statement st) {
                        return wrapStatement(st, Statement.class, countAdder, timeAdder);
                    }
                    return result;
                }
        );
    }

    private <T extends Statement> T wrapStatement(T delegate, Class<T> iface,
                                                   LongAdder countAdder, LongAdder timeAdder) {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if (name.startsWith("execute")) {
                long startNanos = System.nanoTime();
                try {
                    return invokeUnwrapped(delegate, method, args);
                } finally {
                    long elapsedMicros = (System.nanoTime() - startNanos) / 1_000L;
                    countAdder.increment();
                    timeAdder.add(elapsedMicros);
                }
            }
            return invokeUnwrapped(delegate, method, args);
        };
        return iface.cast(Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler));
    }

    private static Object invokeUnwrapped(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ex) {
            throw ex.getTargetException();
        }
    }

    @Override
    public Snapshot snapshot() {
        long pCount = primarySqlCount.sum();
        long pTime = primarySqlTimeMicros.sum();
        long rCount = replicaSqlCount.sum();
        long rTime = replicaSqlTimeMicros.sum();

        int[] pPool = readPool(primaryHikari);
        int[] rPool = readPool(replicaHikari);

        ReplicaHealthMonitor monitor = this.replicaMonitor;
        boolean cluster = monitor != null && monitor.isClusterConfigured();
        Boolean repHealthy = cluster ? monitor.isReplicaHealthy() : null;
        Long repLag = cluster ? monitor.replicaLagSeconds() : null;

        return new Snapshot(
                pCount + rCount,
                pTime + rTime,
                pCount,
                pTime,
                rCount,
                rTime,
                pPool[0], pPool[1], pPool[2], pPool[3],
                rPool[0], rPool[1], rPool[2], rPool[3],
                cluster,
                repHealthy,
                repLag
        );
    }

    private static int[] readPool(HikariDataSource hikari) {
        if (hikari == null) {
            return new int[]{0, 0, 0, 0};
        }
        HikariPoolMXBean mxBean = hikari.getHikariPoolMXBean();
        if (mxBean == null) {
            return new int[]{0, 0, 0, 0};
        }
        return new int[]{
                mxBean.getActiveConnections(),
                mxBean.getIdleConnections(),
                mxBean.getTotalConnections(),
                mxBean.getThreadsAwaitingConnection()
        };
    }
}
