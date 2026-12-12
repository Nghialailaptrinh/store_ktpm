package vn.edu.sales.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:admin-dashboard-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false"
})
@AutoConfigureMockMvc
class AdminDashboardApiIT {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired TokenProvider tokens;
    @Autowired RuntimeTelemetryPort telemetry;

    private String adminToken;
    private String customerToken;
    private Long customerId;

    @BeforeEach
    void setUp() {
        for (String table : List.of("order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users")) {
            jdbc.update("DELETE FROM " + table);
        }
        String adminEmail = "admin-dash-" + UUID.randomUUID() + "@example.test";
        String customerEmail = "cust-dash-" + UUID.randomUUID() + "@example.test";
        users.save(new User(null, adminEmail, "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null));
        customerId = users.save(new User(null, customerEmail, "hash", "Customer", Role.CUSTOMER, UserStatus.ACTIVE, null)).id();
        adminToken = "Bearer " + tokens.generate(adminEmail, Role.ADMIN);
        customerToken = "Bearer " + tokens.generate(customerEmail, Role.CUSTOMER);
    }

    @Test
    void summaryComputesExactSqlAggregatesInConstantQueryCountAndEnforcesAdminRole() throws Exception {
        products.save(new Product(null, "DASH-1", "Active 1", "", new BigDecimal("100000.00"), 10, ProductStatus.ACTIVE, null));
        products.save(new Product(null, "DASH-2", "Active 2", "", new BigDecimal("200000.00"), 5, ProductStatus.ACTIVE, null));
        products.save(new Product(null, "DASH-3", "Inactive 3", "", new BigDecimal("300000.00"), 5, ProductStatus.INACTIVE, null));

        insertOrder("ORD-DASH-1", "COMPLETED", new BigDecimal("125000.50"));
        insertOrder("ORD-DASH-2", "COMPLETED", new BigDecimal("250000.25"));
        insertOrder("ORD-DASH-3", "PENDING", new BigDecimal("999999.00"));
        insertOrder("ORD-DASH-4", "PENDING", new BigDecimal("50000.00"));
        insertOrder("ORD-DASH-5", "CANCELLED", new BigDecimal("777777.00"));
        insertOrder("ORD-DASH-6", "SHIPPING", new BigDecimal("888888.00"));

        // Auth checks: unauthenticated -> 401, CUSTOMER -> 403
        mvc.perform(get("/api/admin/dashboard/summary")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/dashboard/summary").header("Authorization", customerToken))
                .andExpect(status().isForbidden());

        long queriesBefore = telemetry.snapshot().sqlQueryCount();
        var result = mvc.perform(get("/api/admin/dashboard/summary").header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andReturn();
        long queriesAfter = telemetry.snapshot().sqlQueryCount();

        JsonNode body = json.readTree(result.getResponse().getContentAsString());
        assertThat(body.get("totalActiveProducts").asLong()).isEqualTo(2L);
        assertThat(body.get("totalOrders").asLong()).isEqualTo(6L);
        assertThat(body.get("pendingOrders").asLong()).isEqualTo(2L);
        assertThat(new BigDecimal(body.get("completedRevenue").asText()))
                .isEqualByComparingTo(new BigDecimal("375000.75"));

        // Must execute in O(1) SQL queries (1 aggregate SELECT, regardless of number of orders).
        assertThat(queriesAfter - queriesBefore).isLessThanOrEqualTo(2L);
    }

    @Test
    void lowStockEndpointFindsZeroStockProductsBeyondFirstFiftyProductsAndValidatesBounds() throws Exception {
        // Seed 60 well-stocked products first
        for (int i = 1; i <= 60; i++) {
            products.save(new Product(
                    null, "BULK-" + i, "Bulk Product " + i, "",
                    new BigDecimal("100000.00"), 50, ProductStatus.ACTIVE, null));
        }
        // Product #61 and #62 (outside the first 50 products!) have low/zero stock
        products.save(new Product(null, "LOW-61", "Critical Zero Stock", "", new BigDecimal("150000.00"), 0, ProductStatus.ACTIVE, null));
        products.save(new Product(null, "LOW-62", "Near Empty Stock", "", new BigDecimal("150000.00"), 3, ProductStatus.ACTIVE, null));
        products.save(new Product(null, "INACTIVE-ZERO", "Inactive Zero", "", new BigDecimal("150000.00"), 0, ProductStatus.INACTIVE, null));

        // RBAC & bounds validation
        mvc.perform(get("/api/admin/products/low-stock").header("Authorization", customerToken))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/products/low-stock?threshold=-1&limit=5").header("Authorization", adminToken))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/products/low-stock?threshold=5&limit=500").header("Authorization", adminToken))
                .andExpect(status().isBadRequest());

        var res = mvc.perform(get("/api/admin/products/low-stock?threshold=5&limit=5")
                        .header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode arr = json.readTree(res.getResponse().getContentAsString());
        assertThat(arr.size()).isEqualTo(2);
        assertThat(arr.get(0).get("sku").asText()).isEqualTo("LOW-61");
        assertThat(arr.get(0).get("stockQuantity").asInt()).isZero();
        assertThat(arr.get(1).get("sku").asText()).isEqualTo("LOW-62");
        assertThat(arr.get(1).get("stockQuantity").asInt()).isEqualTo(3);
    }

    private void insertOrder(String code, String status, BigDecimal totalAmount) {
        jdbc.update("""
                INSERT INTO orders(order_code, user_id, recipient_name, recipient_phone, shipping_address, status, total_amount, created_at, updated_at)
                VALUES (?, ?, 'Buyer', '0900000000', 'Hanoi', ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, code, customerId, status, totalAmount);
    }
}
