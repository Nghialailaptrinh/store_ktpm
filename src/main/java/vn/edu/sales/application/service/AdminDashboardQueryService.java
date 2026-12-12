package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.AdminDashboardReadStore;
import vn.edu.sales.application.port.out.SalesProjectionPort;

public class AdminDashboardQueryService {
    private final AdminDashboardReadStore readStore;
    private final SalesProjectionPort salesProjection;

    public AdminDashboardQueryService(AdminDashboardReadStore readStore) {
        this(readStore, null);
    }

    public AdminDashboardQueryService(
            AdminDashboardReadStore readStore,
            SalesProjectionPort salesProjection
    ) {
        this.readStore = readStore;
        this.salesProjection = salesProjection;
    }

    public AdminDashboardReadStore.Summary getSummary() {
        return readStore.loadSummary();
    }

    public SalesProjectionPort.DashboardAnalyticsView getProjectedAnalytics(int dailyLimit, int topProductsLimit) {
        if (salesProjection == null) {
            throw new IllegalStateException("SalesProjectionPort chưa được cấu hình");
        }
        return salesProjection.loadProjectedAnalytics(dailyLimit, topProductsLimit);
    }

    public SalesProjectionPort.DashboardAnalyticsView getLiveTransactionalAnalytics(int dailyLimit, int topProductsLimit) {
        if (salesProjection == null) {
            throw new IllegalStateException("SalesProjectionPort chưa được cấu hình");
        }
        return salesProjection.loadLiveTransactionalAnalytics(dailyLimit, topProductsLimit);
    }

    public SalesProjectionPort.RebuildReport rebuildProjections() {
        if (salesProjection == null) {
            throw new IllegalStateException("SalesProjectionPort chưa được cấu hình");
        }
        return salesProjection.rebuildFromAuthoritativeTables();
    }
}
