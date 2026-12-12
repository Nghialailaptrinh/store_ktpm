package vn.edu.sales.api;

import com.fasterxml.jackson.databind.JsonNode;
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
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.NotificationService;
import vn.edu.sales.domain.model.OutboxStatus;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcOutboxEventStore;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:outbox-notif-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.messaging.enabled=false"
})
@AutoConfigureMockMvc
class OutboxAndNotificationApiIT {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired TokenProvider tokens;
    @Autowired JdbcOutboxEventStore outboxStore;
    @Autowired NotificationService notificationService;

    private User admin;
    private User alice;
    private User bob;
    private String adminToken;
    private String aliceToken;
    private String bobToken;
    private Product itemLowStock;

    @BeforeEach
    void setUp() {
        for (String table : List.of(
                "activity_audit_logs", "notifications", "consumer_aggregate_versions", "processed_events", "outbox_events",
                "product_images", "user_avatars", "upload_sessions",
                "order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users"
        )) {
            jdbc.update("DELETE FROM " + table);
        }
        admin = users.save(new User(null, "admin-ob@example.test", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null));
        alice = users.save(new User(null, "alice-ob@example.test", "hash", "Alice", Role.CUSTOMER, UserStatus.ACTIVE, null));
        bob = users.save(new User(null, "bob-ob@example.test", "hash", "Bob", Role.CUSTOMER, UserStatus.ACTIVE, null));

        adminToken = "Bearer " + tokens.generate(admin.email(), Role.ADMIN);
        aliceToken = "Bearer " + tokens.generate(alice.email(), Role.CUSTOMER);
        bobToken = "Bearer " + tokens.generate(bob.email(), Role.CUSTOMER);

        itemLowStock = products.save(new Product(
                null, "OB-KEY-01", "Mechanical Keyboard", "RGB",
                new BigDecimal("1500000.00"), 6, ProductStatus.ACTIVE, null
        ));
    }

    @Test
    void orderCommitPersistsOutboxEventsAtomicallyWhileFailedCheckoutRollsBackOutbox() throws Exception {
        // 1. Failed order (requesting 10 > stock 6) -> 409 and ZERO outbox events persisted!
        mvc.perform(post("/api/orders")
                        .header("Authorization", aliceToken)
                        .header("Idempotency-Key", "idem-fail-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format("""
                                {
                                  "recipientName": "Alice",
                                  "recipientPhone": "0901234567",
                                  "shippingAddress": "Hanoi",
                                  "items": [{"productId": %d, "quantity": 10}]
                                }
                                """, itemLowStock.id())))
                .andExpect(status().isConflict());

        assertThat(outboxStore.countByStatus(OutboxStatus.PENDING)).isZero();

        // 2. Valid order buying 2 units (stock 6 -> 4 <= threshold 5) -> OrderCreated AND StockBelowThreshold persisted in outbox!
        mvc.perform(post("/api/orders")
                        .header("Authorization", aliceToken)
                        .header("Idempotency-Key", "idem-ok-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format("""
                                {
                                  "recipientName": "Alice",
                                  "recipientPhone": "0901234567",
                                  "shippingAddress": "Hanoi",
                                  "items": [{"productId": %d, "quantity": 2}]
                                }
                                """, itemLowStock.id())))
                .andExpect(status().isCreated());

        List<String> eventTypes = jdbc.queryForList(
                "SELECT event_type FROM outbox_events ORDER BY created_at ASC", String.class
        );
        assertThat(eventTypes).contains("StockBelowThreshold", "OrderCreated");

        // Verify no sensitive credentials/PII leaked into event payload
        List<String> payloads = jdbc.queryForList("SELECT payload FROM outbox_events", String.class);
        for (String payload : payloads) {
            assertThat(payload).doesNotContain("password", "Bearer", "0901234567");
        }
    }

    @Test
    void notificationEndpointsSupportUnreadCountPaginationMarkReadAndEnforceRecipientOwnership() throws Exception {
        var n1 = notificationService.notifyUser(
                alice.id(), "ORDER_CREATED", "Đơn #1", "Đặt hàng thành công", "ORDER", "1", "evt-1", "C"
        );
        notificationService.notifyUser(
                alice.id(), "SHIPMENT_UPDATED", "Đơn #1 đang giao", "Đang vận chuyển", "ORDER", "1", "evt-2", "C"
        );

        // Duplicate dedup key is idempotent
        notificationService.notifyUser(
                alice.id(), "ORDER_CREATED", "Đơn #1", "Đặt hàng thành công", "ORDER", "1", "evt-1", "C"
        );

        JsonNode unreadJson = json.readTree(
                mvc.perform(get("/api/users/me/notifications/unread-count").header("Authorization", aliceToken))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString()
        );
        assertThat(unreadJson.get("unreadCount").asLong()).isEqualTo(2L);

        // Bob cannot mark Alice's notification as read -> 404
        mvc.perform(patch("/api/users/me/notifications/" + n1.id() + "/read").header("Authorization", bobToken))
                .andExpect(status().isNotFound());

        // Alice marks n1 read -> unread drops to 1
        mvc.perform(patch("/api/users/me/notifications/" + n1.id() + "/read").header("Authorization", aliceToken))
                .andExpect(status().isNoContent());

        JsonNode listJson = json.readTree(
                mvc.perform(get("/api/users/me/notifications?page=0&size=10").header("Authorization", aliceToken))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString()
        );
        assertThat(listJson.get("totalElements").asLong()).isEqualTo(2L);
        assertThat(listJson.get("unreadCount").asLong()).isEqualTo(1L);

        // Mark all read -> unread drops to 0
        mvc.perform(post("/api/users/me/notifications/read-all").header("Authorization", aliceToken))
                .andExpect(status().isOk());
        assertThat(notificationService.getUnreadCount(alice.email())).isZero();

        // Admin messaging status endpoint enforces ADMIN role
        mvc.perform(get("/api/admin/messaging/status").header("Authorization", aliceToken))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/messaging/status").header("Authorization", adminToken))
                .andExpect(status().isOk());
    }
}
