package vn.edu.sales.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.SalesProjectionPort;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.DomainEventEnvelope;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.messaging.AnalyticsEventSubscriber;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:cqrs-projection-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.messaging.enabled=false"
})
@AutoConfigureMockMvc
class SalesProjectionCqrsApiIT {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired TokenProvider tokens;
    @Autowired AnalyticsEventSubscriber analyticsSubscriber;
    @Autowired SalesProjectionPort salesProjectionPort;

    private User admin;
    private User customer;
    private String adminToken;
    private String customerToken;
    private Product laptop;
    private Product mouse;

    @BeforeEach
    void setUp() {
        for (String table : List.of(
                "daily_sales_summary", "product_sales_summary", "order_status_summary",
                "projected_order_states", "projection_checkpoints",
                "activity_audit_logs", "notifications", "consumer_aggregate_versions", "processed_events", "outbox_events",
                "product_images", "user_avatars", "upload_sessions",
                "order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users"
        )) {
            jdbc.update("DELETE FROM " + table);
        }

        admin = users.save(new User(null, "admin-cqrs@example.test", "hash", "Admin CQRS", Role.ADMIN, UserStatus.ACTIVE, null));
        customer = users.save(new User(null, "cust-cqrs@example.test", "hash", "Customer CQRS", Role.CUSTOMER, UserStatus.ACTIVE, null));
        adminToken = "Bearer " + tokens.generate(admin.email(), Role.ADMIN);
        customerToken = "Bearer " + tokens.generate(customer.email(), Role.CUSTOMER);

        laptop = products.save(new Product(
                null, "CQRS-LAP-01", "ThinkPad X1", "Laptop",
                new BigDecimal("2500000.00"), 30, ProductStatus.ACTIVE, null
        ));
        mouse = products.save(new Product(
                null, "CQRS-MOU-02", "Logitech MX", "Mouse",
                new BigDecimal("500000.00"), 50, ProductStatus.ACTIVE, null
        ));
    }

    @Test
    void enforcesAdminRbacOnAllCqrsEndpoints() throws Exception {
        mvc.perform(get("/api/admin/dashboard/projection-summary")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/dashboard/analytics-live")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/dashboard/projections/rebuild")).andExpect(status().isUnauthorized());

        mvc.perform(get("/api/admin/dashboard/projection-summary").header("Authorization", customerToken))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/dashboard/analytics-live").header("Authorization", customerToken))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/dashboard/projections/rebuild").header("Authorization", customerToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void incrementalProjectionHandlesLifecycleCancellationsAndDuplicatesWithoutDoubleCountingRevenue() throws Exception {
        // Bootstrap empty projection checkpoint first so all subsequent orders flow purely incrementally
        mvc.perform(post("/api/admin/dashboard/projections/rebuild").header("Authorization", adminToken))
                .andExpect(status().isOk());

        // Order A: 2 laptops + 1 mouse = 5,500,000 -> CONFIRMED -> SHIPPING -> COMPLETED
        Long orderA = placeDirectOrder(Map.of(laptop.id(), 2, mouse.id(), 1));
        transitionOrderStatus(orderA, "CONFIRMED");
        transitionOrderStatus(orderA, "SHIPPING");
        transitionOrderStatus(orderA, "COMPLETED");

        // Order B: 1 laptop = 2,500,000 -> CANCELLED
        Long orderB = placeDirectOrder(Map.of(laptop.id(), 1));
        transitionOrderStatus(orderB, "CANCELLED");

        // Order C: 3 mice = 1,500,000 -> stays PENDING
        placeDirectOrder(Map.of(mouse.id(), 3));

        List<DomainEventEnvelope> outboxEnvelopes = readAllOutboxEnvelopesInInsertionOrder();
        assertThat(outboxEnvelopes).hasSize(7);
        for (DomainEventEnvelope env : outboxEnvelopes) {
            analyticsSubscriber.processInTransaction(env);
        }

        // Deliver duplicate OrderCompleted event (both through AnalyticsEventSubscriber and direct adapter call)
        DomainEventEnvelope completedEvent = outboxEnvelopes.stream()
                .filter(e -> "OrderCompleted".equals(e.eventType()))
                .findFirst()
                .orElseThrow();
        analyticsSubscriber.processInTransaction(completedEvent);
        salesProjectionPort.applyProjectedDomainEvent(completedEvent);

        SalesProjectionPort.DashboardAnalyticsView projected = fetchView("/api/admin/dashboard/projection-summary");
        SalesProjectionPort.DashboardAnalyticsView live = fetchView("/api/admin/dashboard/analytics-live");

        assertThat(projected.sourceModel()).isEqualTo("CQRS_READ_MODEL_PROJECTION");
        assertThat(projected.eventualConsistencyNotice()).isTrue();
        assertThat(projected.lastUpdatedAt()).isNotNull();
        assertThat(live.sourceModel()).isEqualTo("LIVE_TRANSACTIONAL_SQL");
        assertThat(live.eventualConsistencyNotice()).isFalse();

        assertViewsMatchExactBusinessMetrics(projected, live);
        assertThat(projected.totalOrders()).isEqualTo(3L);
        assertThat(projected.completedOrders()).isEqualTo(1L);
        assertThat(projected.cancelledOrders()).isEqualTo(1L);
        assertThat(projected.pendingOrders()).isEqualTo(1L);
        assertThat(projected.completedRevenue()).isEqualByComparingTo("5500000.00");
    }

    @Test
    void outOfOrderEventsConvergeIdenticallyWithoutRegressingCompletedOrCancelledState() throws Exception {
        mvc.perform(post("/api/admin/dashboard/projections/rebuild").header("Authorization", adminToken))
                .andExpect(status().isOk());

        // Order D: created (v=1) then cancelled (v=5) -> deliver v=5 FIRST, then v=1 LATE
        Long orderD = placeDirectOrder(Map.of(laptop.id(), 1, mouse.id(), 2));
        transitionOrderStatus(orderD, "CANCELLED");

        // Order E: created (v=1) -> CONFIRMED (v=2) -> SHIPPING (v=3) -> COMPLETED (v=4)
        // Deliver COMPLETED (v=4) FIRST, then v=1, v=2, v=3 LATE!
        Long orderE = placeDirectOrder(Map.of(laptop.id(), 2));
        transitionOrderStatus(orderE, "CONFIRMED");
        transitionOrderStatus(orderE, "SHIPPING");
        transitionOrderStatus(orderE, "COMPLETED");

        List<DomainEventEnvelope> all = readAllOutboxEnvelopesInInsertionOrder();
        // Deliver terminal events (v=5, v=4) BEFORE creation/intermediate events (v=1, v=2, v=3)
        List<DomainEventEnvelope> terminalFirst = all.stream()
                .sorted((a, b) -> Long.compare(b.aggregateVersion(), a.aggregateVersion()))
                .toList();

        for (DomainEventEnvelope env : terminalFirst) {
            analyticsSubscriber.processInTransaction(env);
            // Also invoke adapter directly to prove per-order ledger guards version regression independently
            salesProjectionPort.applyProjectedDomainEvent(env);
        }

        SalesProjectionPort.DashboardAnalyticsView projected = fetchView("/api/admin/dashboard/projection-summary");
        SalesProjectionPort.DashboardAnalyticsView live = fetchView("/api/admin/dashboard/analytics-live");

        assertViewsMatchExactBusinessMetrics(projected, live);
        assertThat(projected.totalOrders()).isEqualTo(2L);
        assertThat(projected.completedOrders()).isEqualTo(1L);
        assertThat(projected.cancelledOrders()).isEqualTo(1L);
        assertThat(projected.pendingOrders()).isEqualTo(0L);
        assertThat(projected.completedRevenue()).isEqualByComparingTo("5000000.00");
    }

    @Test
    void rebuildReconcilesDriftedProjectionTablesAgainstAuthoritativeSource() throws Exception {
        Long order1 = placeDirectOrder(Map.of(laptop.id(), 1, mouse.id(), 1));
        transitionOrderStatus(order1, "CONFIRMED");
        transitionOrderStatus(order1, "SHIPPING");
        transitionOrderStatus(order1, "COMPLETED");

        Long order2 = placeDirectOrder(Map.of(mouse.id(), 2));
        transitionOrderStatus(order2, "CANCELLED");

        // Simulate corrupted/drifted projection tables
        jdbc.update("DELETE FROM order_status_summary");
        jdbc.update("INSERT INTO order_status_summary (status, order_count, total_amount, updated_at) VALUES ('COMPLETED', 999, 999999999.00, CURRENT_TIMESTAMP)");
        jdbc.update("DELETE FROM daily_sales_summary");
        jdbc.update("DELETE FROM product_sales_summary");

        var rebuildRes = mvc.perform(post("/api/admin/dashboard/projections/rebuild")
                        .header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andReturn();

        SalesProjectionPort.RebuildReport report = json.readValue(
                rebuildRes.getResponse().getContentAsString(),
                SalesProjectionPort.RebuildReport.class
        );
        assertThat(report.projectedOrdersCount()).isEqualTo(2L);
        assertThat(report.reconciledCompletedRevenue()).isEqualByComparingTo("3000000.00");
        assertThat(report.rebuiltAt()).isNotNull();

        SalesProjectionPort.DashboardAnalyticsView projected = fetchView("/api/admin/dashboard/projection-summary");
        SalesProjectionPort.DashboardAnalyticsView live = fetchView("/api/admin/dashboard/analytics-live");

        assertThat(projected.lastRebuiltAt()).isNotNull();
        assertViewsMatchExactBusinessMetrics(projected, live);
    }

    private Long placeDirectOrder(Map<Long, Integer> productQuantities) throws Exception {
        List<Map<String, Object>> lines = productQuantities.entrySet().stream()
                .map(e -> Map.<String, Object>of("productId", e.getKey(), "quantity", e.getValue()))
                .toList();
        String payload = json.writeValueAsString(Map.of(
                "recipientName", "Nguyễn Văn A",
                "recipientPhone", "0901234567",
                "shippingAddress", "1 Đại Cồ Việt, Hà Nội",
                "items", lines
        ));
        var res = mvc.perform(post("/api/orders")
                        .header("Authorization", customerToken)
                        .header("Idempotency-Key", "cqrs-ord-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        return json.readTree(res.getResponse().getContentAsString()).get("id").asLong();
    }

    private void transitionOrderStatus(Long orderId, String nextStatus) throws Exception {
        mvc.perform(patch("/api/admin/orders/" + orderId + "/status")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("status", nextStatus))))
                .andExpect(status().isOk());
    }

    private List<DomainEventEnvelope> readAllOutboxEnvelopesInInsertionOrder() {
        return jdbc.query(
                "SELECT payload FROM outbox_events ORDER BY created_at ASC",
                (rs, rn) -> parseEnvelope(rs.getString("payload"))
        );
    }

    private DomainEventEnvelope parseEnvelope(String rawJson) {
        try {
            return json.readValue(rawJson, DomainEventEnvelope.class);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to parse outbox envelope JSON", ex);
        }
    }

    private SalesProjectionPort.DashboardAnalyticsView fetchView(String path) throws Exception {
        var res = mvc.perform(get(path).header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andReturn();
        return json.readValue(res.getResponse().getContentAsString(), SalesProjectionPort.DashboardAnalyticsView.class);
    }

    private static void assertViewsMatchExactBusinessMetrics(
            SalesProjectionPort.DashboardAnalyticsView projected,
            SalesProjectionPort.DashboardAnalyticsView live
    ) {
        assertThat(projected.totalActiveProducts()).isEqualTo(live.totalActiveProducts());
        assertThat(projected.totalOrders()).isEqualTo(live.totalOrders());
        assertThat(projected.pendingOrders()).isEqualTo(live.pendingOrders());
        assertThat(projected.completedOrders()).isEqualTo(live.completedOrders());
        assertThat(projected.cancelledOrders()).isEqualTo(live.cancelledOrders());
        assertThat(projected.completedRevenue()).isEqualByComparingTo(live.completedRevenue());

        assertThat(projected.statusBreakdown()).hasSameSizeAs(live.statusBreakdown());
        for (int i = 0; i < live.statusBreakdown().size(); i++) {
            var p = projected.statusBreakdown().get(i);
            var l = live.statusBreakdown().get(i);
            assertThat(p.status()).isEqualTo(l.status());
            assertThat(p.orderCount()).isEqualTo(l.orderCount());
            assertThat(p.totalAmount()).isEqualByComparingTo(l.totalAmount());
        }

        assertThat(projected.recentDailySales()).hasSameSizeAs(live.recentDailySales());
        for (int i = 0; i < live.recentDailySales().size(); i++) {
            var p = projected.recentDailySales().get(i);
            var l = live.recentDailySales().get(i);
            assertThat(p.salesDate()).isEqualTo(l.salesDate());
            assertThat(p.ordersCount()).isEqualTo(l.ordersCount());
            assertThat(p.completedCount()).isEqualTo(l.completedCount());
            assertThat(p.cancelledCount()).isEqualTo(l.cancelledCount());
            assertThat(p.grossOrderedAmount()).isEqualByComparingTo(l.grossOrderedAmount());
            assertThat(p.completedRevenue()).isEqualByComparingTo(l.completedRevenue());
        }

        assertThat(projected.topProducts()).hasSameSizeAs(live.topProducts());
        for (int i = 0; i < live.topProducts().size(); i++) {
            var p = projected.topProducts().get(i);
            var l = live.topProducts().get(i);
            assertThat(p.productId()).isEqualTo(l.productId());
            assertThat(p.unitsOrdered()).isEqualTo(l.unitsOrdered());
            assertThat(p.unitsCompleted()).isEqualTo(l.unitsCompleted());
            assertThat(p.unitsCancelled()).isEqualTo(l.unitsCancelled());
            assertThat(p.completedRevenue()).isEqualByComparingTo(l.completedRevenue());
        }
    }
}
