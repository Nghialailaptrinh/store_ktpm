package vn.edu.sales.infrastructure.persistence.order;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.sales.application.port.out.AdminDashboardReadStore;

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

    public JdbcAdminDashboardReadStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Summary loadSummary() {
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
