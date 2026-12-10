package vn.edu.sales.infrastructure.persistence.order;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.AdminDashboardReadStore;
import vn.edu.sales.infrastructure.persistence.ReplicaHealthMonitor;

import java.math.BigDecimal;

@Repository
public class JdbcAdminDashboardReadStore implements AdminDashboardReadStore {
    private static final String SUMMARY_SQL = """
            SELECT
                (SELECT COUNT(*) FROM products WHERE status = 'ACTIVE') AS total_active_products,
                COUNT(*) AS total_orders,
                COALESCE(SUM(CASE WHEN status = 'PENDING' THEN 1 ELSE 0 END), 0) AS pending_orders,
                COALESCE(SUM(CASE WHEN status = 'COMPLETED' THEN total_amount ELSE 0 END), 0) AS completed_revenue
            FROM orders
            """;

    private final JdbcTemplate jdbc;
    private final ReplicaHealthMonitor replicaMonitor;

    public JdbcAdminDashboardReadStore(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    @Autowired
    public JdbcAdminDashboardReadStore(
            JdbcTemplate jdbc,
            @Autowired(required = false) ReplicaHealthMonitor replicaMonitor
    ) {
        this.jdbc = jdbc;
        this.replicaMonitor = replicaMonitor;
    }

    @Override
    public Summary loadSummary() {
        if (replicaMonitor != null) {
            return replicaMonitor.executeEventualRead(this::querySummary);
        }
        return querySummary();
    }

    private Summary querySummary() {
        return jdbc.queryForObject(SUMMARY_SQL, (rs, rowNum) -> {
            BigDecimal revenue = rs.getBigDecimal("completed_revenue");
            return new Summary(
                    rs.getLong("total_active_products"),
                    rs.getLong("total_orders"),
                    rs.getLong("pending_orders"),
                    revenue != null ? revenue : BigDecimal.ZERO
            );
        });
    }
}
