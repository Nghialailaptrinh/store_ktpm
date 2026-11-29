package vn.edu.sales.infrastructure.persistence;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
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

public class DataSourceTelemetryRecorder implements RuntimeTelemetryPort {
    private final LongAdder sqlQueryCount = new LongAdder();
    private final LongAdder sqlTotalTimeMicros = new LongAdder();
    private volatile HikariDataSource hikariDataSource;

    public DataSource wrap(DataSource delegate) {
        if (delegate instanceof HikariDataSource hikari) {
            this.hikariDataSource = hikari;
        }
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = invokeUnwrapped(delegate, method, args);
                    if ("getConnection".equals(method.getName()) && result instanceof Connection conn) {
                        return wrapConnection(conn);
                    }
                    return result;
                }
        );
    }

    private Connection wrapConnection(Connection delegate) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    Object result = invokeUnwrapped(delegate, method, args);
                    String name = method.getName();
                    if ("prepareStatement".equals(name) && result instanceof PreparedStatement ps) {
                        return wrapStatement(ps, PreparedStatement.class);
                    }
                    if ("createStatement".equals(name) && result instanceof Statement st) {
                        return wrapStatement(st, Statement.class);
                    }
                    return result;
                }
        );
    }

    private <T extends Statement> T wrapStatement(T delegate, Class<T> iface) {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if (name.startsWith("execute")) {
                long startNanos = System.nanoTime();
                try {
                    return invokeUnwrapped(delegate, method, args);
                } finally {
                    long elapsedMicros = (System.nanoTime() - startNanos) / 1_000L;
                    sqlQueryCount.increment();
                    sqlTotalTimeMicros.add(elapsedMicros);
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
        int active = 0;
        int idle = 0;
        int total = 0;
        int waiting = 0;
        HikariDataSource hikari = this.hikariDataSource;
        if (hikari != null) {
            HikariPoolMXBean mxBean = hikari.getHikariPoolMXBean();
            if (mxBean != null) {
                active = mxBean.getActiveConnections();
                idle = mxBean.getIdleConnections();
                total = mxBean.getTotalConnections();
                waiting = mxBean.getThreadsAwaitingConnection();
            }
        }
        return new Snapshot(sqlQueryCount.sum(), sqlTotalTimeMicros.sum(), active, idle, total, waiting);
    }
}
