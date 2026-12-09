package vn.edu.sales.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.application.port.out.CartStore;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:cart-concurrency-hardening;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=15000",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.security.rate-limit.max-requests-per-minute=10000"
})
@AutoConfigureMockMvc
class CartAndCheckoutConcurrencyIT {
    private static final String CHECKOUT_BODY = """
            {"recipientName":"Hardening Buyer","recipientPhone":"0901234567","shippingAddress":"144 Xuan Thuy"}
            """;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired TokenProvider tokens;
    @Autowired CartService cartService;
    @Autowired CartStore cartStore;

    private String buyerEmail;
    private String buyerToken;
    private Product productX;
    private Product productY;

    @BeforeEach
    void setUp() {
        for (String table : List.of("order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users")) {
            jdbc.update("DELETE FROM " + table);
        }
        buyerEmail = "cart-race-" + UUID.randomUUID() + "@example.test";
        users.save(new User(null, buyerEmail, "hash", "Race Buyer", Role.CUSTOMER, UserStatus.ACTIVE, null));
        buyerToken = "Bearer " + tokens.generate(buyerEmail, Role.CUSTOMER);
        productX = products.save(new Product(null, "SKU-X", "Product X", "Desc X", new BigDecimal("100000.00"), 50, ProductStatus.ACTIVE, null));
        productY = products.save(new Product(null, "SKU-Y", "Product Y", "Desc Y", new BigDecimal("200000.00"), 50, ProductStatus.ACTIVE, null));
    }

    @RepeatedTest(5)
    void concurrentCheckoutAndPutNeverSilentlyLosesNewlyAddedProductY() throws Exception {
        cartService.put(buyerEmail, productX.id(), 1);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> checkoutFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(post("/api/cart/checkout")
                                .header("Authorization", buyerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(CHECKOUT_BODY))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> putYFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(put("/api/cart/items/" + productY.id())
                                .header("Authorization", buyerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quantity\":2}"))
                        .andReturn().getResponse().getStatus();
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(checkoutFuture.get(15, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(putYFuture.get(15, TimeUnit.SECONDS)).isEqualTo(200);
        }

        Integer orderedYQty = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM order_items WHERE product_id = ?",
                Integer.class, productY.id());
        int cartYQty = cartService.mine(buyerEmail).stream()
                .filter(l -> l.productId().equals(productY.id()))
                .mapToInt(CartStore.Line::quantity)
                .sum();

        // Product Y must EITHER be purchased in the order (qty=2) OR preserved intact in the cart (qty=2).
        // It must NEVER be silently wiped out by checkout's carts.clear(userId).
        assertThat(orderedYQty + cartYQty).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productY.id()))
                .isEqualTo(50 - orderedYQty);
    }

    @RepeatedTest(3)
    void concurrentCheckoutAndRemoveProducesConsistentOrderAndInventory() throws Exception {
        cartService.put(buyerEmail, productX.id(), 2);

        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> checkoutFuture = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(post("/api/cart/checkout")
                                .header("Authorization", buyerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(CHECKOUT_BODY))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> removeFuture = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(delete("/api/cart/items/" + productX.id())
                                .header("Authorization", buyerToken))
                        .andReturn().getResponse().getStatus();
            });
            start.countDown();
            int checkoutStatus = checkoutFuture.get(15, TimeUnit.SECONDS);
            int removeStatus = removeFuture.get(15, TimeUnit.SECONDS);
            assertThat(removeStatus).isEqualTo(204);
            assertThat(checkoutStatus).isIn(201, 409);

            int ordersCount = jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class);
            int stockX = jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productX.id());
            if (checkoutStatus == 201) {
                assertThat(ordersCount).isEqualTo(1);
                assertThat(stockX).isEqualTo(48);
            } else {
                assertThat(ordersCount).isZero();
                assertThat(stockX).isEqualTo(50);
            }
            assertThat(cartService.mine(buyerEmail)).isEmpty();
        }
    }

    @RepeatedTest(3)
    void concurrentCheckoutAndClearProducesConsistentOrderAndInventory() throws Exception {
        cartService.put(buyerEmail, productX.id(), 3);

        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> checkoutFuture = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(post("/api/cart/checkout")
                                .header("Authorization", buyerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(CHECKOUT_BODY))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> clearFuture = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(delete("/api/cart")
                                .header("Authorization", buyerToken))
                        .andReturn().getResponse().getStatus();
            });
            start.countDown();
            int checkoutStatus = checkoutFuture.get(15, TimeUnit.SECONDS);
            assertThat(clearFuture.get(15, TimeUnit.SECONDS)).isEqualTo(204);
            assertThat(checkoutStatus).isIn(201, 409);

            int ordersCount = jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class);
            int stockX = jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productX.id());
            assertThat(ordersCount).isEqualTo(checkoutStatus == 201 ? 1 : 0);
            assertThat(stockX).isEqualTo(checkoutStatus == 201 ? 47 : 50);
            assertThat(cartService.mine(buyerEmail)).isEmpty();
        }
    }

    @Test
    void twoCheckoutsWithSameIdempotencyKeyCreateOneOrderAndDifferentKeysRejectSecond() throws Exception {
        cartService.put(buyerEmail, productX.id(), 2);
        String sameKey = "idem-same-" + UUID.randomUUID();

        var firstRes = mvc.perform(post("/api/cart/checkout")
                        .header("Authorization", buyerToken)
                        .header("Idempotency-Key", sameKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CHECKOUT_BODY))
                .andExpect(status().isCreated())
                .andReturn();
        var secondRes = mvc.perform(post("/api/cart/checkout")
                        .header("Authorization", buyerToken)
                        .header("Idempotency-Key", sameKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CHECKOUT_BODY))
                .andExpect(status().isCreated())
                .andReturn();

        JsonNode firstJson = json.readTree(firstRes.getResponse().getContentAsString());
        JsonNode secondJson = json.readTree(secondRes.getResponse().getContentAsString());
        assertThat(secondJson.get("id").asLong()).isEqualTo(firstJson.get("id").asLong());

        // Different Idempotency-Key after cart is emptied must fail with 409 (empty cart)
        mvc.perform(post("/api/cart/checkout")
                        .header("Authorization", buyerToken)
                        .header("Idempotency-Key", "idem-other-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CHECKOUT_BODY))
                .andExpect(status().isConflict());

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productX.id())).isEqualTo(48);
    }

    @Test
    void concurrentCartIncrementDoesNotLoseUpdatesAndUpsertWithSameQuantityIsIdempotent() throws Exception {
        int threads = 20;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return mvc.perform(post("/api/cart/items/" + productX.id() + "/increment")
                                    .header("Authorization", buyerToken)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"quantity\":1}"))
                            .andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> f : futures) {
                assertThat(f.get(15, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }

        int finalQty = cartService.mine(buyerEmail).stream()
                .filter(l -> l.productId().equals(productX.id()))
                .mapToInt(CartStore.Line::quantity)
                .sum();
        assertThat(finalQty).isEqualTo(threads);

        // Calling put() repeatedly with the exact same quantity must succeed cleanly (no duplicate-key error on 0 affected rows).
        Long userId = users.findByEmail(buyerEmail).orElseThrow().id();
        cartStore.put(userId, productX.id(), threads);
        cartStore.put(userId, productX.id(), threads);
        assertThat(cartStore.findByUser(userId)).hasSize(1);
        assertThat(cartStore.findByUser(userId).getFirst().quantity()).isEqualTo(threads);
    }
}
