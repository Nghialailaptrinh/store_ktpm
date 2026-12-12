package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.DomainEventEnvelope;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Outbound port for Phase 3.12 CQRS Admin Dashboard Read Model & Live Transactional Analytics baseline.
 *
 * Architectural boundary (Section XV.3):
 *   - Read Model projections serve dashboard analytics only (`EVENTUAL` consistency with explicit freshness metadata).
 *   - Checkout inventory, payment confirmation, idempotency, and order state transitions NEVER consult projections.
 */
public interface SalesProjectionPort {

    DashboardAnalyticsView loadProjectedAnalytics(int dailyLimit, int topProductsLimit);

    DashboardAnalyticsView loadLiveTransactionalAnalytics(int dailyLimit, int topProductsLimit);

    RebuildReport rebuildFromAuthoritativeTables();

    void applyProjectedDomainEvent(DomainEventEnvelope envelope);

    record DashboardAnalyticsView(
            String sourceModel,
            long totalActiveProducts,
            long totalOrders,
            long pendingOrders,
            long completedOrders,
            long cancelledOrders,
            BigDecimal completedRevenue,
            List<StatusMetric> statusBreakdown,
            List<DailySalesMetric> recentDailySales,
            List<TopProductMetric> topProducts,
            Instant lastUpdatedAt,
            Instant lastRebuiltAt,
            boolean eventualConsistencyNotice
    ) {}

    record StatusMetric(
            String status,
            long orderCount,
            BigDecimal totalAmount
    ) {}

    record DailySalesMetric(
            LocalDate salesDate,
            long ordersCount,
            long completedCount,
            long cancelledCount,
            BigDecimal grossOrderedAmount,
            BigDecimal completedRevenue
    ) {}

    record TopProductMetric(
            Long productId,
            String productName,
            long unitsOrdered,
            long unitsCompleted,
            long unitsCancelled,
            BigDecimal completedRevenue
    ) {}

    record RebuildReport(
            long projectedOrdersCount,
            long projectedDaysCount,
            long projectedProductsCount,
            BigDecimal reconciledCompletedRevenue,
            long durationMs,
            Instant rebuiltAt
    ) {}
}
