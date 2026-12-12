package vn.edu.sales.infrastructure.persistence.order;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.sales.application.port.out.SalesProjectionPort;
import vn.edu.sales.domain.model.DomainEventEnvelope;
import vn.edu.sales.infrastructure.messaging.RabbitTopologyConstants;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;
import vn.edu.sales.infrastructure.persistence.ReplicaHealthMonitor;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * JDBC implementation of Phase 3.12 CQRS Admin Dashboard Read Model & Live Transactional Analytics baseline.
 *
 * Guarantees (Section XV.3):
 *   - Portable SQL compatible with both MySQL 8.4 and H2 MySQL-mode.
 *   - Per-order projection ledger (`projected_order_states`) prevents double revenue counting,
 *     handles cancellations, and converges identically even when domain events arrive out of order.
 *   - Set-based atomic `rebuildFromAuthoritativeTables()` reconciles Read Model against authoritative
 *     `products`, `orders`, and `order_items` tables.
 */
@Repository
public class JdbcSalesProjectionAdapter implements SalesProjectionPort {
    private static final String CHECKPOINT_NAME = "ADMIN_DASHBOARD";
    private static final TypeReference<List<ProjectedItem>> ITEM_LIST_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ReplicaHealthMonitor replicaMonitor;

    @Autowired
    public JdbcSalesProjectionAdapter(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            @Autowired(required = false) ReplicaHealthMonitor replicaMonitor
    ) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.replicaMonitor = replicaMonitor;
    }

    @Override
    public DashboardAnalyticsView loadLiveTransactionalAnalytics(int dailyLimit, int topProductsLimit) {
        int safeDays = Math.max(1, Math.min(90, dailyLimit));
        int safeTop = Math.max(1, Math.min(50, topProductsLimit));
        if (replicaMonitor != null) {
            return replicaMonitor.executeEventualRead(() -> queryLiveTransactional(safeDays, safeTop));
        }
        return queryLiveTransactional(safeDays, safeTop);
    }

    private DashboardAnalyticsView queryLiveTransactional(int dailyLimit, int topProductsLimit) {
        Long activeProductsBoxed = jdbc.queryForObject(
                "SELECT COUNT(*) FROM products WHERE status = 'ACTIVE'",
                Long.class
        );
        long activeProducts = activeProductsBoxed != null ? activeProductsBoxed : 0L;

        List<StatusMetric> statusBreakdown = jdbc.query("""
                SELECT CONCAT('', status) AS status,
                       COUNT(*) AS order_count,
                       COALESCE(SUM(total_amount), 0) AS total_amount
                FROM orders
                GROUP BY CONCAT('', status)
                ORDER BY status ASC
                """,
                (rs, rn) -> new StatusMetric(
                        rs.getString("status"),
                        rs.getLong("order_count"),
                        nonNullMoney(rs.getBigDecimal("total_amount"))
                )
        );

        long totalOrders = 0L;
        long pendingOrders = 0L;
        long completedOrders = 0L;
        long cancelledOrders = 0L;
        BigDecimal completedRevenue = BigDecimal.ZERO;
        for (StatusMetric sm : statusBreakdown) {
            totalOrders += sm.orderCount();
            switch (sm.status()) {
                case "PENDING" -> pendingOrders = sm.orderCount();
                case "COMPLETED" -> {
                    completedOrders = sm.orderCount();
                    completedRevenue = sm.totalAmount();
                }
                case "CANCELLED" -> cancelledOrders = sm.orderCount();
                default -> {
                }
            }
        }

        List<DailySalesMetric> dailySales = jdbc.query("""
                SELECT CAST(created_at AS DATE) AS sales_date,
                       COUNT(*) AS orders_count,
                       COALESCE(SUM(CASE WHEN status = 'COMPLETED' THEN 1 ELSE 0 END), 0) AS completed_count,
                       COALESCE(SUM(CASE WHEN status = 'CANCELLED' THEN 1 ELSE 0 END), 0) AS cancelled_count,
                       COALESCE(SUM(total_amount), 0) AS gross_ordered_amount,
                       COALESCE(SUM(CASE WHEN status = 'COMPLETED' THEN total_amount ELSE 0 END), 0) AS completed_revenue
                FROM orders
                GROUP BY CAST(created_at AS DATE)
                ORDER BY sales_date DESC
                LIMIT ?
                """,
                (rs, rn) -> new DailySalesMetric(
                        rs.getDate("sales_date").toLocalDate(),
                        rs.getLong("orders_count"),
                        rs.getLong("completed_count"),
                        rs.getLong("cancelled_count"),
                        nonNullMoney(rs.getBigDecimal("gross_ordered_amount")),
                        nonNullMoney(rs.getBigDecimal("completed_revenue"))
                ),
                dailyLimit
        );

        List<TopProductMetric> topProducts = jdbc.query("""
                SELECT oi.product_id,
                       MAX(oi.product_name) AS product_name,
                       COALESCE(SUM(oi.quantity), 0) AS units_ordered,
                       COALESCE(SUM(CASE WHEN o.status = 'COMPLETED' THEN oi.quantity ELSE 0 END), 0) AS units_completed,
                       COALESCE(SUM(CASE WHEN o.status = 'CANCELLED' THEN oi.quantity ELSE 0 END), 0) AS units_cancelled,
                       COALESCE(SUM(CASE WHEN o.status = 'COMPLETED' THEN oi.unit_price * oi.quantity ELSE 0 END), 0) AS completed_revenue
                FROM order_items oi
                JOIN orders o ON o.id = oi.order_id
                GROUP BY oi.product_id
                ORDER BY completed_revenue DESC, units_completed DESC, oi.product_id ASC
                LIMIT ?
                """,
                (rs, rn) -> new TopProductMetric(
                        rs.getLong("product_id"),
                        rs.getString("product_name"),
                        rs.getLong("units_ordered"),
                        rs.getLong("units_completed"),
                        rs.getLong("units_cancelled"),
                        nonNullMoney(rs.getBigDecimal("completed_revenue"))
                ),
                topProductsLimit
        );

        Instant now = Instant.now();
        return new DashboardAnalyticsView(
                "LIVE_TRANSACTIONAL_SQL",
                activeProducts,
                totalOrders,
                pendingOrders,
                completedOrders,
                cancelledOrders,
                completedRevenue,
                statusBreakdown,
                dailySales,
                topProducts,
                now,
                null,
                false
        );
    }

    @Override
    public DashboardAnalyticsView loadProjectedAnalytics(int dailyLimit, int topProductsLimit) {
        int safeDays = Math.max(1, Math.min(90, dailyLimit));
        int safeTop = Math.max(1, Math.min(50, topProductsLimit));

        CheckpointRow cp = loadCheckpoint();
        if (cp == null) {
            rebuildFromAuthoritativeTables();
            cp = loadCheckpoint();
        }

        final CheckpointRow resolvedCp = cp;
        if (replicaMonitor != null) {
            return replicaMonitor.executeEventualRead(() -> queryProjectionTables(resolvedCp, safeDays, safeTop));
        }
        return queryProjectionTables(resolvedCp, safeDays, safeTop);
    }

    private CheckpointRow loadCheckpoint() {
        List<CheckpointRow> rows = ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.query(
                "SELECT active_products_count, updated_at, last_rebuilt_at FROM projection_checkpoints WHERE projection_name = ?",
                (rs, rn) -> {
                    Timestamp up = rs.getTimestamp("updated_at");
                    Timestamp reb = rs.getTimestamp("last_rebuilt_at");
                    return new CheckpointRow(
                            rs.getLong("active_products_count"),
                            up != null ? up.toInstant() : Instant.now(),
                            reb != null ? reb.toInstant() : null
                    );
                },
                CHECKPOINT_NAME
        ));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private DashboardAnalyticsView queryProjectionTables(CheckpointRow cp, int dailyLimit, int topProductsLimit) {
        List<StatusMetric> statusBreakdown = jdbc.query("""
                SELECT status, order_count, total_amount
                FROM order_status_summary
                WHERE order_count > 0
                ORDER BY status ASC
                """,
                (rs, rn) -> new StatusMetric(
                        rs.getString("status"),
                        rs.getLong("order_count"),
                        nonNullMoney(rs.getBigDecimal("total_amount"))
                )
        );

        long totalOrders = 0L;
        long pendingOrders = 0L;
        long completedOrders = 0L;
        long cancelledOrders = 0L;
        BigDecimal completedRevenue = BigDecimal.ZERO;
        for (StatusMetric sm : statusBreakdown) {
            totalOrders += sm.orderCount();
            switch (sm.status()) {
                case "PENDING" -> pendingOrders = sm.orderCount();
                case "COMPLETED" -> {
                    completedOrders = sm.orderCount();
                    completedRevenue = sm.totalAmount();
                }
                case "CANCELLED" -> cancelledOrders = sm.orderCount();
                default -> {
                }
            }
        }

        List<DailySalesMetric> dailySales = jdbc.query("""
                SELECT sales_date, orders_count, completed_count, cancelled_count, gross_ordered_amount, completed_revenue
                FROM daily_sales_summary
                ORDER BY sales_date DESC
                LIMIT ?
                """,
                (rs, rn) -> new DailySalesMetric(
                        rs.getDate("sales_date").toLocalDate(),
                        rs.getLong("orders_count"),
                        rs.getLong("completed_count"),
                        rs.getLong("cancelled_count"),
                        nonNullMoney(rs.getBigDecimal("gross_ordered_amount")),
                        nonNullMoney(rs.getBigDecimal("completed_revenue"))
                ),
                dailyLimit
        );

        List<TopProductMetric> topProducts = jdbc.query("""
                SELECT product_id, product_name, units_ordered, units_completed, units_cancelled, completed_revenue
                FROM product_sales_summary
                ORDER BY completed_revenue DESC, units_completed DESC, product_id ASC
                LIMIT ?
                """,
                (rs, rn) -> new TopProductMetric(
                        rs.getLong("product_id"),
                        rs.getString("product_name"),
                        rs.getLong("units_ordered"),
                        rs.getLong("units_completed"),
                        rs.getLong("units_cancelled"),
                        nonNullMoney(rs.getBigDecimal("completed_revenue"))
                ),
                topProductsLimit
        );

        return new DashboardAnalyticsView(
                "CQRS_READ_MODEL_PROJECTION",
                cp != null ? cp.activeProductsCount() : 0L,
                totalOrders,
                pendingOrders,
                completedOrders,
                cancelledOrders,
                completedRevenue,
                statusBreakdown,
                dailySales,
                topProducts,
                cp != null ? cp.updatedAt() : Instant.now(),
                cp != null ? cp.lastRebuiltAt() : null,
                true
        );
    }

    @Override
    @Transactional
    public void applyProjectedDomainEvent(DomainEventEnvelope env) {
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            ensureInitializedBeforeIncrementalApply();
            Instant now = Instant.now();
            Timestamp nowTs = Timestamp.from(now);

            String type = env.eventType();
            if ("ProductCreated".equals(type) || "ProductUpdated".equals(type) || "ProductsBatchImported".equals(type)) {
                Long activeCount = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM products WHERE status = 'ACTIVE'",
                        Long.class
                );
                updateCheckpoint(activeCount != null ? activeCount : 0L, env.eventId(), nowTs, null);
                return null;
            }

            if (!"OrderCreated".equals(type)
                    && !"ShipmentStatusChanged".equals(type)
                    && !"OrderCompleted".equals(type)
                    && !"OrderCancelled".equals(type)) {
                return null;
            }

            Map<String, Object> payload = env.payload();
            Long orderId = parseLong(payload.get("orderId"), env.aggregateId());
            String nextStatus = payload.get("status") != null ? String.valueOf(payload.get("status")) : null;
            if (orderId == null || nextStatus == null || nextStatus.isBlank()) {
                return null;
            }
            long version = env.aggregateVersion();
            BigDecimal amount = parseMoney(payload.get("totalAmount"));
            LocalDate salesDate = parseSalesDate(payload.get("salesDate"), env.occurredAt());
            List<ProjectedItem> payloadItems = extractItems(payload.get("items"));
            String serializedItems = serializeItems(payloadItems);

            List<OrderLedgerRow> existingRows = jdbc.query(
                    "SELECT * FROM projected_order_states WHERE order_id = ? FOR UPDATE",
                    (rs, rn) -> new OrderLedgerRow(
                            rs.getLong("order_id"),
                            rs.getDate("sales_date").toLocalDate(),
                            rs.getString("applied_status"),
                            rs.getLong("applied_version"),
                            nonNullMoney(rs.getBigDecimal("total_amount")),
                            rs.getString("items_json"),
                            rs.getInt("revenue_counted") != 0,
                            rs.getInt("cancelled_counted") != 0,
                            rs.getInt("items_ordered_counted") != 0
                    ),
                    orderId
            );

            if (existingRows.isEmpty()) {
                boolean isCompleted = "COMPLETED".equals(nextStatus);
                boolean isCancelled = "CANCELLED".equals(nextStatus);

                jdbc.update("""
                        INSERT INTO projected_order_states (
                            order_id, sales_date, applied_status, applied_version, total_amount,
                            items_json, revenue_counted, cancelled_counted, items_ordered_counted, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                        """,
                        orderId,
                        Date.valueOf(salesDate),
                        nextStatus,
                        version,
                        amount,
                        serializedItems,
                        isCompleted ? 1 : 0,
                        isCancelled ? 1 : 0,
                        nowTs
                );

                addStatusDelta(nextStatus, 1L, amount, nowTs);
                addDailyDelta(
                        salesDate,
                        1L,
                        isCompleted ? 1L : 0L,
                        isCancelled ? 1L : 0L,
                        amount,
                        isCompleted ? amount : BigDecimal.ZERO,
                        nowTs
                );
                for (ProjectedItem item : payloadItems) {
                    addProductDelta(
                            item.productId(),
                            item.productName(),
                            item.quantity(),
                            isCompleted ? item.quantity() : 0L,
                            isCancelled ? item.quantity() : 0L,
                            isCompleted ? item.lineTotal() : BigDecimal.ZERO,
                            nowTs
                    );
                }
            } else {
                OrderLedgerRow existing = existingRows.get(0);
                if (version <= existing.appliedVersion() || nextStatus.equals(existing.appliedStatus())) {
                    return null;
                }

                BigDecimal orderAmount = existing.totalAmount();
                List<ProjectedItem> items = !payloadItems.isEmpty()
                        ? payloadItems
                        : deserializeItems(existing.itemsJson());

                addStatusDelta(existing.appliedStatus(), -1L, orderAmount.negate(), nowTs);
                addStatusDelta(nextStatus, 1L, orderAmount, nowTs);

                boolean nextRevCounted = existing.revenueCounted();
                boolean nextCancCounted = existing.cancelledCounted();

                if ("COMPLETED".equals(nextStatus) && !existing.revenueCounted()) {
                    addDailyDelta(existing.salesDate(), 0L, 1L, 0L, BigDecimal.ZERO, orderAmount, nowTs);
                    for (ProjectedItem item : items) {
                        addProductDelta(item.productId(), item.productName(), 0L, item.quantity(), 0L, item.lineTotal(), nowTs);
                    }
                    nextRevCounted = true;
                } else if ("CANCELLED".equals(nextStatus) && !existing.cancelledCounted()) {
                    long compDelta = existing.revenueCounted() ? -1L : 0L;
                    BigDecimal revDelta = existing.revenueCounted() ? orderAmount.negate() : BigDecimal.ZERO;
                    addDailyDelta(existing.salesDate(), 0L, compDelta, 1L, BigDecimal.ZERO, revDelta, nowTs);
                    for (ProjectedItem item : items) {
                        long unitCompDelta = existing.revenueCounted() ? -item.quantity() : 0L;
                        BigDecimal itemRevDelta = existing.revenueCounted() ? item.lineTotal().negate() : BigDecimal.ZERO;
                        addProductDelta(item.productId(), item.productName(), 0L, unitCompDelta, item.quantity(), itemRevDelta, nowTs);
                    }
                    nextRevCounted = false;
                    nextCancCounted = true;
                }

                jdbc.update("""
                        UPDATE projected_order_states
                        SET applied_status = ?,
                            applied_version = ?,
                            revenue_counted = ?,
                            cancelled_counted = ?,
                            updated_at = ?
                        WHERE order_id = ?
                        """,
                        nextStatus,
                        version,
                        nextRevCounted ? 1 : 0,
                        nextCancCounted ? 1 : 0,
                        nowTs,
                        orderId
                );
            }

            touchCheckpointEvent(env.eventId(), nowTs);
            return null;
        });
    }

    @Override
    @Transactional
    public RebuildReport rebuildFromAuthoritativeTables() {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            long t0 = System.nanoTime();
            Instant now = Instant.now();
            Timestamp nowTs = Timestamp.from(now);

            jdbc.update("DELETE FROM daily_sales_summary");
            jdbc.update("DELETE FROM product_sales_summary");
            jdbc.update("DELETE FROM order_status_summary");
            jdbc.update("DELETE FROM projected_order_states");

            jdbc.update("""
                    INSERT INTO order_status_summary (status, order_count, total_amount, updated_at)
                    SELECT status, COUNT(*), COALESCE(SUM(total_amount), 0), ?
                    FROM orders
                    GROUP BY status
                    """, nowTs);

            jdbc.update("""
                    INSERT INTO daily_sales_summary (
                        sales_date, orders_count, cancelled_count, completed_count,
                        gross_ordered_amount, completed_revenue, updated_at
                    )
                    SELECT CAST(created_at AS DATE) AS sales_date,
                           COUNT(*),
                           COALESCE(SUM(CASE WHEN status = 'CANCELLED' THEN 1 ELSE 0 END), 0),
                           COALESCE(SUM(CASE WHEN status = 'COMPLETED' THEN 1 ELSE 0 END), 0),
                           COALESCE(SUM(total_amount), 0),
                           COALESCE(SUM(CASE WHEN status = 'COMPLETED' THEN total_amount ELSE 0 END), 0),
                           ?
                    FROM orders
                    GROUP BY CAST(created_at AS DATE)
                    """, nowTs);

            jdbc.update("""
                    INSERT INTO product_sales_summary (
                        product_id, product_name, units_ordered, units_cancelled,
                        units_completed, completed_revenue, updated_at
                    )
                    SELECT oi.product_id,
                           MAX(oi.product_name),
                           COALESCE(SUM(oi.quantity), 0),
                           COALESCE(SUM(CASE WHEN o.status = 'CANCELLED' THEN oi.quantity ELSE 0 END), 0),
                           COALESCE(SUM(CASE WHEN o.status = 'COMPLETED' THEN oi.quantity ELSE 0 END), 0),
                           COALESCE(SUM(CASE WHEN o.status = 'COMPLETED' THEN oi.unit_price * oi.quantity ELSE 0 END), 0),
                           ?
                    FROM order_items oi
                    JOIN orders o ON o.id = oi.order_id
                    GROUP BY oi.product_id
                    """, nowTs);

            jdbc.update("""
                    INSERT INTO projected_order_states (
                        order_id, sales_date, applied_status, applied_version, total_amount,
                        items_json, revenue_counted, cancelled_counted, items_ordered_counted, updated_at
                    )
                    SELECT id,
                           CAST(created_at AS DATE),
                           status,
                           CASE status
                               WHEN 'PENDING' THEN 1
                               WHEN 'CONFIRMED' THEN 2
                               WHEN 'SHIPPING' THEN 3
                               WHEN 'COMPLETED' THEN 4
                               WHEN 'CANCELLED' THEN 5
                               ELSE 1
                           END,
                           total_amount,
                           '[]',
                           CASE WHEN status = 'COMPLETED' THEN 1 ELSE 0 END,
                           CASE WHEN status = 'CANCELLED' THEN 1 ELSE 0 END,
                           1,
                           ?
                    FROM orders
                    """, nowTs);

            // Align Analytics consumer aggregate versions so stale pre-rebuild events cannot regress rebuilt orders
            jdbc.update(
                    "DELETE FROM consumer_aggregate_versions WHERE consumer_name = ? AND aggregate_type = 'ORDER'",
                    RabbitTopologyConstants.ANALYTICS_QUEUE
            );
            jdbc.update("""
                    INSERT INTO consumer_aggregate_versions (
                        consumer_name, aggregate_type, aggregate_id, last_version, updated_at
                    )
                    SELECT ?, 'ORDER', CONCAT('', order_id), applied_version, ?
                    FROM projected_order_states
                    """,
                    RabbitTopologyConstants.ANALYTICS_QUEUE,
                    nowTs
            );

            Long activeProductsBoxed = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM products WHERE status = 'ACTIVE'",
                    Long.class
            );
            long activeProducts = activeProductsBoxed != null ? activeProductsBoxed : 0L;
            updateCheckpoint(activeProducts, "REBUILD", nowTs, nowTs);

            Long ordersCount = jdbc.queryForObject("SELECT COUNT(*) FROM projected_order_states", Long.class);
            Long daysCount = jdbc.queryForObject("SELECT COUNT(*) FROM daily_sales_summary", Long.class);
            Long prodsCount = jdbc.queryForObject("SELECT COUNT(*) FROM product_sales_summary", Long.class);
            BigDecimal compRev = jdbc.queryForObject(
                    "SELECT COALESCE(SUM(total_amount), 0) FROM order_status_summary WHERE status = 'COMPLETED'",
                    BigDecimal.class
            );
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            return new RebuildReport(
                    ordersCount != null ? ordersCount : 0L,
                    daysCount != null ? daysCount : 0L,
                    prodsCount != null ? prodsCount : 0L,
                    nonNullMoney(compRev),
                    elapsedMs,
                    now
            );
        });
    }

    private void ensureInitializedBeforeIncrementalApply() {
        Long cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM projection_checkpoints WHERE projection_name = ?",
                Long.class,
                CHECKPOINT_NAME
        );
        if (cnt == null || cnt == 0L) {
            Long existingOrders = jdbc.queryForObject("SELECT COUNT(*) FROM orders", Long.class);
            Long projectedOrders = jdbc.queryForObject("SELECT COUNT(*) FROM projected_order_states", Long.class);
            if (existingOrders != null && existingOrders > 0L && (projectedOrders == null || projectedOrders == 0L)) {
                rebuildFromAuthoritativeTables();
                return;
            }
            Timestamp nowTs = Timestamp.from(Instant.now());
            Long activeProducts = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM products WHERE status = 'ACTIVE'",
                    Long.class
            );
            jdbc.update("""
                    INSERT INTO projection_checkpoints (
                        projection_name, active_products_count, last_event_id, last_event_at, last_rebuilt_at, updated_at
                    ) VALUES (?, ?, NULL, NULL, NULL, ?)
                    """,
                    CHECKPOINT_NAME,
                    activeProducts != null ? activeProducts : 0L,
                    nowTs
            );
        }
    }

    private void updateCheckpoint(long activeProducts, String eventId, Timestamp nowTs, Timestamp rebuiltTs) {
        int updated = jdbc.update("""
                UPDATE projection_checkpoints
                SET active_products_count = ?,
                    last_event_id = ?,
                    last_event_at = ?,
                    last_rebuilt_at = COALESCE(?, last_rebuilt_at),
                    updated_at = ?
                WHERE projection_name = ?
                """,
                activeProducts,
                eventId,
                nowTs,
                rebuiltTs,
                nowTs,
                CHECKPOINT_NAME
        );
        if (updated == 0) {
            jdbc.update("""
                    INSERT INTO projection_checkpoints (
                        projection_name, active_products_count, last_event_id, last_event_at, last_rebuilt_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    CHECKPOINT_NAME,
                    activeProducts,
                    eventId,
                    nowTs,
                    rebuiltTs,
                    nowTs
            );
        }
    }

    private void touchCheckpointEvent(String eventId, Timestamp nowTs) {
        jdbc.update("""
                UPDATE projection_checkpoints
                SET last_event_id = ?,
                    last_event_at = ?,
                    updated_at = ?
                WHERE projection_name = ?
                """,
                eventId,
                nowTs,
                nowTs,
                CHECKPOINT_NAME
        );
    }

    private void addStatusDelta(String status, long countDelta, BigDecimal amountDelta, Timestamp nowTs) {
        int updated = jdbc.update("""
                UPDATE order_status_summary
                SET order_count = order_count + ?,
                    total_amount = total_amount + ?,
                    updated_at = ?
                WHERE status = ?
                """,
                countDelta,
                amountDelta,
                nowTs,
                status
        );
        if (updated == 0 && countDelta > 0) {
            jdbc.update("""
                    INSERT INTO order_status_summary (status, order_count, total_amount, updated_at)
                    VALUES (?, ?, ?, ?)
                    """,
                    status,
                    countDelta,
                    amountDelta,
                    nowTs
            );
        }
    }

    private void addDailyDelta(
            LocalDate date,
            long ordersDelta,
            long completedDelta,
            long cancelledDelta,
            BigDecimal grossDelta,
            BigDecimal revenueDelta,
            Timestamp nowTs
    ) {
        Date sqlDate = Date.valueOf(date);
        int updated = jdbc.update("""
                UPDATE daily_sales_summary
                SET orders_count = orders_count + ?,
                    completed_count = completed_count + ?,
                    cancelled_count = cancelled_count + ?,
                    gross_ordered_amount = gross_ordered_amount + ?,
                    completed_revenue = completed_revenue + ?,
                    updated_at = ?
                WHERE sales_date = ?
                """,
                ordersDelta,
                completedDelta,
                cancelledDelta,
                grossDelta,
                revenueDelta,
                nowTs,
                sqlDate
        );
        if (updated == 0) {
            jdbc.update("""
                    INSERT INTO daily_sales_summary (
                        sales_date, orders_count, completed_count, cancelled_count,
                        gross_ordered_amount, completed_revenue, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    sqlDate,
                    ordersDelta,
                    completedDelta,
                    cancelledDelta,
                    grossDelta,
                    revenueDelta,
                    nowTs
            );
        }
    }

    private void addProductDelta(
            Long productId,
            String productName,
            long orderedDelta,
            long completedDelta,
            long cancelledDelta,
            BigDecimal revenueDelta,
            Timestamp nowTs
    ) {
        if (productId == null) {
            return;
        }
        String safeName = (productName == null || productName.isBlank()) ? ("Product #" + productId) : productName;
        int updated = jdbc.update("""
                UPDATE product_sales_summary
                SET product_name = ?,
                    units_ordered = units_ordered + ?,
                    units_completed = units_completed + ?,
                    units_cancelled = units_cancelled + ?,
                    completed_revenue = completed_revenue + ?,
                    updated_at = ?
                WHERE product_id = ?
                """,
                safeName,
                orderedDelta,
                completedDelta,
                cancelledDelta,
                revenueDelta,
                nowTs,
                productId
        );
        if (updated == 0) {
            jdbc.update("""
                    INSERT INTO product_sales_summary (
                        product_id, product_name, units_ordered, units_completed,
                        units_cancelled, completed_revenue, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    productId,
                    safeName,
                    orderedDelta,
                    completedDelta,
                    cancelledDelta,
                    revenueDelta,
                    nowTs
            );
        }
    }

    @SuppressWarnings("unchecked")
    private List<ProjectedItem> extractItems(Object rawItems) {
        if (!(rawItems instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<ProjectedItem> items = new ArrayList<>(list.size());
        for (Object el : list) {
            if (el instanceof Map<?, ?> m) {
                Map<String, Object> map = (Map<String, Object>) m;
                Long pid = parseLong(map.get("productId"), null);
                String pname = map.get("productName") != null ? String.valueOf(map.get("productName")) : "";
                long qty = parseLong(map.get("quantity"), "0");
                BigDecimal lineTotal = parseMoney(map.get("lineTotal"));
                if (pid != null && qty > 0) {
                    items.add(new ProjectedItem(pid, pname, qty, lineTotal));
                }
            }
        }
        return items;
    }

    private String serializeItems(List<ProjectedItem> items) {
        try {
            return objectMapper.writeValueAsString(items);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private List<ProjectedItem> deserializeItems(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(rawJson, ITEM_LIST_TYPE);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static Long parseLong(Object primary, String fallback) {
        if (primary instanceof Number n) {
            return n.longValue();
        }
        String candidate = primary != null ? String.valueOf(primary) : fallback;
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(candidate.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static BigDecimal parseMoney(Object raw) {
        if (raw == null) {
            return BigDecimal.ZERO;
        }
        if (raw instanceof BigDecimal bd) {
            return bd;
        }
        if (raw instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        try {
            return new BigDecimal(String.valueOf(raw).trim());
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }

    private static LocalDate parseSalesDate(Object rawDate, Instant occurredAt) {
        if (rawDate != null) {
            String s = String.valueOf(rawDate).trim();
            if (!s.isEmpty()) {
                try {
                    return LocalDate.parse(s);
                } catch (Exception ignored) {
                }
            }
        }
        return occurredAt != null
                ? LocalDate.ofInstant(occurredAt, ZoneId.systemDefault())
                : LocalDate.now();
    }

    private static BigDecimal nonNullMoney(BigDecimal val) {
        return val != null ? val : BigDecimal.ZERO;
    }

    public record ProjectedItem(
            Long productId,
            String productName,
            long quantity,
            BigDecimal lineTotal
    ) {}

    private record CheckpointRow(
            long activeProductsCount,
            Instant updatedAt,
            Instant lastRebuiltAt
    ) {}

    private record OrderLedgerRow(
            long orderId,
            LocalDate salesDate,
            String appliedStatus,
            long appliedVersion,
            BigDecimal totalAmount,
            String itemsJson,
            boolean revenueCounted,
            boolean cancelledCounted,
            boolean itemsOrderedCounted
    ) {}
}
