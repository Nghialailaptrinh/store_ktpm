package vn.edu.sales.application.port.out;

import java.math.BigDecimal;

public interface AdminDashboardReadStore {
    Summary loadSummary();

    record Summary(
            long totalActiveProducts,
            long totalOrders,
            long pendingOrders,
            BigDecimal completedRevenue
    ) {}
}
