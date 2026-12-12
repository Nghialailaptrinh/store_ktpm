package vn.edu.sales.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.CartService;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("mysql")
@EnabledIfSystemProperty(named = "mysql.it.enabled", matches = "true")
class MySqlCheckoutConcurrencyIT {
    private static final String CHECKOUT = """
            {"recipientName":"MySQL test customer","recipientPhone":"0900000000","shippingAddress":"MySQL test address"}
            """;

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;
    @Autowired private ProductRepository products;
    @Autowired private TokenProvider tokens;
    @Autowired private CartService carts;

    private Long userId;
    private Long productId;
    private String email;
    private String authorization;
    private String key;

    @BeforeEach
    void setUp() {
        String unique = UUID.randomUUID().toString();
        email = "mysql-checkout-" + unique + "@example.test";
        key = "mysql-checkout-" + unique;
        User user = users.save(new User(null, email, "not-used-test-hash", "MySQL checkout test",
                Role.CUSTOMER, UserStatus.ACTIVE, null));
        userId = user.id();
        Product product = products.save(new Product(null, "MYSQL-" + unique, "MySQL checkout test product", "",
                new BigDecimal("25.00"), 10, ProductStatus.ACTIVE, null));
        productId = product.id();
        authorization = "Bearer " + tokens.generate(email, Role.CUSTOMER);
        carts.put(email, productId, 2);
    }

    @AfterEach
    void cleanUp() {
        if (productId != null) {
            jdbc.update("DELETE FROM inventory_movements WHERE product_id = ?", productId);
        }
        if (userId != null) {
            jdbc.update("DELETE FROM order_idempotency WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM order_items WHERE order_id IN (SELECT id FROM orders WHERE user_id = ?)", userId);
            jdbc.update("DELETE FROM orders WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM cart_items WHERE user_id = ?", userId);
        }
        if (productId != null) {
            jdbc.update("DELETE FROM products WHERE id = ?", productId);
        }
        if (userId != null) {
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    @Test
    void concurrentCheckoutRequestsWithSameKeyCreateOneOrderAndOneStockDeduction() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = executor.submit(() -> checkout(start));
            var second = executor.submit(() -> checkout(start));
            start.countDown();

            MvcResult response1 = first.get(30, TimeUnit.SECONDS);
            MvcResult response2 = second.get(30, TimeUnit.SECONDS);
            assertThat(response1.getResponse().getStatus()).isEqualTo(201);
            assertThat(response2.getResponse().getStatus()).isEqualTo(201);

            long firstOrderId = json.readTree(response1.getResponse().getContentAsString()).path("id").asLong();
            long secondOrderId = json.readTree(response2.getResponse().getContentAsString()).path("id").asLong();
            assertThat(firstOrderId).isPositive();
            assertThat(secondOrderId).isEqualTo(firstOrderId);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = ?", Integer.class, userId))
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_idempotency WHERE user_id = ? AND operation = 'CHECKOUT_CART' AND request_key = ?",
                    Integer.class, userId, key)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
                    .isEqualTo(8);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements WHERE product_id = ? AND movement_type = 'SALE'",
                    Integer.class, productId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items WHERE user_id = ?", Integer.class, userId))
                    .isZero();
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void concurrentCheckoutRequestsWithoutIdempotencyKeyCreateExactlyOneOrderUnderRepeatableRead() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = executor.submit(() -> checkoutWithoutKey(start));
            var second = executor.submit(() -> checkoutWithoutKey(start));
            start.countDown();

            MvcResult response1 = first.get(30, TimeUnit.SECONDS);
            MvcResult response2 = second.get(30, TimeUnit.SECONDS);
            assertThat(java.util.List.of(response1.getResponse().getStatus(), response2.getResponse().getStatus()))
                    .containsExactlyInAnyOrder(201, 409);

            MvcResult conflict = response1.getResponse().getStatus() == 409 ? response1 : response2;
            assertThat(json.readTree(conflict.getResponse().getContentAsString()).path("code").asText())
                    .isEqualTo("BUSINESS_CONFLICT");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = ?", Integer.class, userId))
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
                    .isEqualTo(8);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements WHERE product_id = ? AND movement_type = 'SALE'",
                    Integer.class, productId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items WHERE user_id = ?", Integer.class, userId))
                    .isZero();
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private MvcResult checkout(CountDownLatch start) throws Exception {
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting to start concurrent checkout");
        }
        return mvc.perform(post("/api/cart/checkout")
                        .header("Authorization", authorization)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CHECKOUT))
                .andReturn();
    }

    private MvcResult checkoutWithoutKey(CountDownLatch start) throws Exception {
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting to start concurrent checkout without key");
        }
        return mvc.perform(post("/api/cart/checkout")
                        .header("Authorization", authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CHECKOUT))
                .andReturn();
    }
}
