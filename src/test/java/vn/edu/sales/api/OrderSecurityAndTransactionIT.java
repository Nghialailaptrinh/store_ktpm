package vn.edu.sales.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import vn.edu.sales.application.port.out.InventoryStore;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.service.OrderService;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.infrastructure.persistence.product.JdbcInventoryStore;
import vn.edu.sales.support.MemberAApiTestSupport;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import(OrderSecurityAndTransactionIT.FaultConfig.class)
class OrderSecurityAndTransactionIT extends MemberAApiTestSupport {
    @Autowired private ProductRepository products;
    @Autowired private ProductReadCache productCache;
    @Autowired private OrderService orders;
    @Autowired private FaultingInventoryStore faultingInventory;

    @Test
    void customerCannotReadOrCancelAnotherCustomersOrder() throws Exception {
        String adminToken = adminToken();
        long productId = createProduct(adminToken, 5);
        String ownerToken = customerToken("owner");
        String otherCustomerToken = customerToken("other");
        String orderBody = orderBody(productId, 1);
        var created = mvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + ownerToken)
                        .header("Idempotency-Key", "owner-order-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody))
                .andExpect(status().isCreated())
                .andReturn();
        long orderId = payload(created).path("id").asLong();

        mvc.perform(get("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + otherCustomerToken))
                .andExpect(status().isNotFound());
        mvc.perform(patch("/api/orders/{id}/cancel", orderId)
                        .header("Authorization", "Bearer " + otherCustomerToken))
                .andExpect(status().isNotFound());

        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
                .isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements WHERE product_id = ? " +
                "AND movement_type = 'SALE_REVERSAL'", Integer.class, productId)).isZero();
    }

    @Test
    void customerCannotAccessAdminEndpointsOrMutateStock() throws Exception {
        String adminToken = adminToken();
        long productId = createProduct(adminToken, 5);
        String customerToken = customerToken("forbidden");
        List<MockHttpServletRequestBuilder> forbiddenRequests = List.of(
                get("/api/admin/orders"),
                post("/api/products").content("""
                        {"sku":"CUSTOMER-CREATE","name":"Forbidden","price":10.00,"stockQuantity":1}
                        """),
                patch("/api/products/{id}/stock", productId).content("{\"stockQuantity\":99}"),
                post("/api/admin/products/{id}/inventory/adjustments", productId)
                        .content("{\"quantityChange\":50,\"note\":\"forbidden\"}")
        );

        for (MockHttpServletRequestBuilder request : forbiddenRequests) {
            mvc.perform(request.header("Authorization", "Bearer " + customerToken)
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isForbidden());
        }

        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
                .isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements WHERE product_id = ?",
                Integer.class, productId)).isEqualTo(1);
    }

    @Test
    void failedOrderCreationRollsBackInventoryAndOrderAtomically() throws Exception {
        String adminToken = adminToken();
        long productId = createProduct(adminToken, 5);
        String customerEmail = "rollback-customer@example.test";
        createUser(customerEmail, Role.CUSTOMER);
        faultingInventory.failAfterNextRecord();

        assertThatThrownBy(() -> orders.create(customerEmail, "Rollback customer", "0900000000",
                "Test address", List.of(new OrderService.CreateLine(productId, 2))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Injected failure after inventory write");

        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
                .isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_items", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements WHERE product_id = ? " +
                "AND movement_type = 'SALE'", Integer.class, productId)).isZero();
    }

    @Test
    void stockUpdateEvictsProductCacheImmediatelyAfterCommit() throws Exception {
        String adminToken = adminToken();
        long productId = createProduct(adminToken, 5);
        Product cached = productCache.getOrLoad(productId, products::findById).orElseThrow();
        assertThat(cached.stockQuantity()).isEqualTo(5);

        mvc.perform(patch("/api/products/{id}/stock", productId)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stockQuantity\":8}"))
                .andExpect(status().isOk());

        assertThat(productCache.get(productId)).isEmpty();
        Product reloaded = productCache.getOrLoad(productId, products::findById).orElseThrow();
        assertThat(reloaded.stockQuantity()).isEqualTo(8);
    }

    private String adminToken() throws Exception {
        String email = "order-security-admin@example.test";
        createUser(email, Role.ADMIN);
        return login(email, ORIGINAL);
    }

    private String customerToken(String suffix) throws Exception {
        String email = "order-security-" + suffix + "@example.test";
        createUser(email, Role.CUSTOMER);
        return login(email, ORIGINAL);
    }

    private long createProduct(String adminToken, int stock) throws Exception {
        var created = mvc.perform(post("/api/products")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sku":"ORDER-SEC-%s","name":"Security test product",
                                 "price":25.00,"stockQuantity":%d}
                                """.formatted(UUID.randomUUID(), stock)))
                .andExpect(status().isCreated())
                .andReturn();
        return payload(created).path("id").asLong();
    }

    private String orderBody(long productId, int quantity) {
        return """
                {"recipientName":"Order owner","recipientPhone":"0900000000","shippingAddress":"Test address",
                 "items":[{"productId":%d,"quantity":%d}]}
                """.formatted(productId, quantity);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FaultConfig {
        @Bean
        @Primary
        FaultingInventoryStore faultingInventoryStore(JdbcInventoryStore delegate) {
            return new FaultingInventoryStore(delegate);
        }
    }

    static class FaultingInventoryStore implements InventoryStore {
        private final JdbcInventoryStore delegate;
        private volatile boolean failAfterNextRecord;

        FaultingInventoryStore(JdbcInventoryStore delegate) {
            this.delegate = delegate;
        }

        void failAfterNextRecord() {
            failAfterNextRecord = true;
        }

        @Override
        public void record(Long productId, Long orderId, String type, int quantityChange, int stockBefore,
                           int stockAfter, String referenceCode, String note, Long actorUserId) {
            delegate.record(productId, orderId, type, quantityChange, stockBefore, stockAfter,
                    referenceCode, note, actorUserId);
            if (failAfterNextRecord) {
                failAfterNextRecord = false;
                throw new IllegalStateException("Injected failure after inventory write");
            }
        }

        @Override
        public List<Movement> byProduct(Long productId) {
            return delegate.byProduct(productId);
        }
    }
}
