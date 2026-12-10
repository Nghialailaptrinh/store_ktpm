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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.MockMvc;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("mysql")
@EnabledIfSystemProperty(named = "mysql.it.enabled", matches = "true")
class MySqlConcurrencyIT {
    private static final String CHECKOUT = """
            {"recipientName":"MySQL concurrency test","recipientPhone":"0900000000","shippingAddress":"MySQL test address"}
            """;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private ProductRepository products;
    @Autowired private TokenProvider tokens;
    @Autowired private CartService carts;

    private final List<Long> userIds = new ArrayList<>();
    private Long productId;

    @BeforeEach
    void createProduct() {
        String unique = UUID.randomUUID().toString();
        Product product = products.save(new Product(null, "MYSQL-RACE-" + unique,
                "MySQL concurrency test product", "", new BigDecimal("25.00"),
                10, ProductStatus.ACTIVE, null));
        productId = product.id();
    }

    @AfterEach
    void cleanUp() {
        if (productId != null) {
            jdbc.update("DELETE FROM inventory_movements WHERE product_id = ?", productId);
            jdbc.update("DELETE FROM order_items WHERE product_id = ?", productId);
        }
        for (Long userId : userIds) {
            jdbc.update("DELETE FROM order_idempotency WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM cart_items WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM orders WHERE user_id = ?", userId);
        }
        if (productId != null) {
            jdbc.update("DELETE FROM products WHERE id = ?", productId);
        }
        for (Long userId : userIds) {
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
        userIds.clear();
    }

    @Test
    void hundredConcurrentBuyersForStockTenSellsExactlyTenWithoutOversell() throws Exception {
        List<Buyer> buyers = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            buyers.add(createBuyer());
        }

        List<MvcResult> responses = concurrentPurchases(buyers);

        assertThat(responses).hasSize(100);
        assertThat(responses).filteredOn(result -> result.getResponse().getStatus() == 201).hasSize(10);
        List<MvcResult> conflicts = responses.stream()
                .filter(result -> result.getResponse().getStatus() == 409)
                .toList();
        assertThat(conflicts).hasSize(90);
        for (MvcResult conflict : conflicts) {
            assertThat(json.readTree(conflict.getResponse().getContentAsString()).path("code").asText())
                    .isEqualTo("BUSINESS_CONFLICT");
        }
        assertThat(orderCount()).isEqualTo(10);
        assertThat(saleCount()).isEqualTo(10);
        assertThat(stock()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products WHERE stock_quantity < 0", Integer.class))
                .isZero();
    }

    @Test
    void twoBuyersCompetingForLastUnitAllowsExactlyOneOrder() throws Exception {
        jdbc.update("UPDATE products SET stock_quantity = 1 WHERE id = ?", productId);
        List<MvcResult> responses = concurrentPurchases(List.of(createBuyer(), createBuyer()));

        assertThat(responses).extracting(result -> result.getResponse().getStatus())
                .containsExactlyInAnyOrder(201, 409);
        assertThat(orderCount()).isEqualTo(1);
        assertThat(saleCount()).isEqualTo(1);
        assertThat(stock()).isZero();
    }

    @Test
    void rapidDuplicateCheckoutWithSameIdempotencyKeyCreatesSingleOrder() throws Exception {
        Buyer buyer = createBuyer();
        carts.put(buyer.email(), productId, 2);
        String key = "mysql-rapid-" + UUID.randomUUID();
        int requests = 12;
        var executor = Executors.newFixedThreadPool(requests);
        var start = new CountDownLatch(1);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                futures.add(executor.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start duplicate checkout");
                    }
                    return mvc.perform(post("/api/cart/checkout")
                                    .header("Authorization", buyer.authorization())
                                    .header("Idempotency-Key", key)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(CHECKOUT))
                            .andReturn();
                }));
            }
            start.countDown();
            List<MvcResult> responses = new ArrayList<>();
            for (Future<MvcResult> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }

            assertThat(responses).hasSize(requests);
            assertThat(responses).allSatisfy(result -> assertThat(result.getResponse().getStatus()).isEqualTo(201));
            List<Long> returnedIds = new ArrayList<>();
            for (MvcResult response : responses) {
                returnedIds.add(json.readTree(response.getResponse().getContentAsString()).path("id").asLong());
            }
            assertThat(returnedIds).doesNotContain(0L).containsOnly(returnedIds.get(0));
            assertThat(orderCount()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_idempotency WHERE user_id = ? " +
                    "AND operation = 'CHECKOUT_CART' AND request_key = ?", Integer.class, buyer.id(), key)).isEqualTo(1);
            assertThat(stock()).isEqualTo(8);
            assertThat(saleCount()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items WHERE user_id = ?",
                    Integer.class, buyer.id())).isZero();
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void allTwentyFiveConcurrentBuyersSucceedWhenStockIsSufficientWithoutSpuriousDeadlock() throws Exception {
        jdbc.update("UPDATE products SET stock_quantity = 25 WHERE id = ?", productId);
        List<Buyer> buyers = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            buyers.add(createBuyer());
        }

        List<MvcResult> responses = concurrentPurchases(buyers);

        assertThat(responses).hasSize(25);
        assertThat(responses).allSatisfy(result -> assertThat(result.getResponse().getStatus()).isEqualTo(201));
        assertThat(orderCount()).isEqualTo(25);
        assertThat(saleCount()).isEqualTo(25);
        assertThat(stock()).isZero();
    }

    @Test
    void cancellingOrderConcurrentlyRestoresStockAtMostOnce() throws Exception {
        Buyer buyer = createBuyer();
        long orderId = createOrder(buyer);
        assertThat(stock()).isEqualTo(9);

        int requests = 8;
        var executor = Executors.newFixedThreadPool(requests);
        var start = new CountDownLatch(1);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                futures.add(executor.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start concurrent cancellations");
                    }
                    return mvc.perform(patch("/api/orders/{id}/cancel", orderId)
                                    .header("Authorization", buyer.authorization()))
                            .andReturn();
                }));
            }
            start.countDown();
            List<MvcResult> responses = new ArrayList<>();
            for (Future<MvcResult> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }
            List<MvcResult> succeeded = responses.stream()
                    .filter(result -> result.getResponse().getStatus() == 200)
                    .toList();
            List<MvcResult> conflicts = responses.stream()
                    .filter(result -> result.getResponse().getStatus() == 409)
                    .toList();
            assertThat(succeeded).hasSize(1);
            assertThat(json.readTree(succeeded.get(0).getResponse().getContentAsString()).path("status").asText())
                    .isEqualTo("CANCELLED");
            assertThat(conflicts).hasSize(requests - 1);
            for (MvcResult conflict : conflicts) {
                assertThat(json.readTree(conflict.getResponse().getContentAsString()).path("code").asText())
                        .isEqualTo("BUSINESS_CONFLICT");
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(stock()).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = ? AND status = 'CANCELLED'",
                Integer.class, buyer.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements WHERE product_id = ? " +
                "AND movement_type = 'SALE'", Integer.class, productId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements WHERE product_id = ? " +
                "AND movement_type = 'SALE_REVERSAL'", Integer.class, productId)).isEqualTo(1);
    }

    private Buyer createBuyer() {
        String email = "mysql-race-" + UUID.randomUUID() + "@example.test";
        User user = users.save(new User(null, email, "test-only-hash", "MySQL race buyer",
                Role.CUSTOMER, UserStatus.ACTIVE, null));
        userIds.add(user.id());
        return new Buyer(user.id(), email, "Bearer " + tokens.generate(email, Role.CUSTOMER));
    }

    private List<MvcResult> concurrentPurchases(List<Buyer> buyers) throws Exception {
        var executor = Executors.newFixedThreadPool(buyers.size());
        var start = new CountDownLatch(1);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (Buyer buyer : buyers) {
                futures.add(executor.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start concurrent purchase");
                    }
                    return mvc.perform(post("/api/orders")
                                    .header("Authorization", buyer.authorization())
                                    .header("Idempotency-Key", "mysql-buy-" + UUID.randomUUID())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("""
                                            {"recipientName":"Buyer","recipientPhone":"0900000000",
                                             "shippingAddress":"MySQL test address",
                                             "items":[{"productId":%d,"quantity":1}]}
                                            """.formatted(productId)))
                            .andReturn();
                }));
            }
            start.countDown();
            List<MvcResult> responses = new ArrayList<>();
            for (Future<MvcResult> future : futures) {
                responses.add(future.get(90, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    private long createOrder(Buyer buyer) throws Exception {
        String body = """
                {"recipientName":"Buyer","recipientPhone":"0900000000","shippingAddress":"MySQL test address",
                 "items":[{"productId":%d,"quantity":1}]}
                """.formatted(productId);
        MvcResult result = mvc.perform(post("/api/orders")
                        .header("Authorization", buyer.authorization())
                        .header("Idempotency-Key", "mysql-cancel-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        return json.readTree(result.getResponse().getContentAsString()).path("id").asLong();
    }

    private int orderCount() {
        return jdbc.queryForObject("SELECT COUNT(DISTINCT o.id) FROM orders o " +
                "JOIN order_items i ON i.order_id = o.id WHERE i.product_id = ?", Integer.class, productId);
    }

    private int saleCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements WHERE product_id = ? " +
                "AND movement_type = 'SALE'", Integer.class, productId);
    }

    private int stock() {
        return jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId);
    }

    private record Buyer(Long id, String email, String authorization) {
    }
}
