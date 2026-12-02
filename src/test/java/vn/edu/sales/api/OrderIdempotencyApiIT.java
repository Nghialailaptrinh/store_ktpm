package vn.edu.sales.api;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.support.MemberAApiTestSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OrderIdempotencyApiIT extends MemberAApiTestSupport {

    private String admin() throws Exception {
        createUser("idempotency-admin@example.test", Role.ADMIN);
        return login("idempotency-admin@example.test", ORIGINAL);
    }

    private long product(String adminToken, int stock) throws Exception {
        var result = mvc.perform(post("/api/products")
                .header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"sku":"IDEM-PROD-1","name":"Test Keyboard","price":100.00,"stockQuantity":%d}
                        """.formatted(stock)))
                .andExpect(status().isCreated())
                .andReturn();
        return payload(result).path("id").asLong();
    }

    @Test
    void replayReturnsOriginalOrderWithoutDoubleDeduction() throws Exception {
        String adminToken = admin();
        long productId = product(adminToken, 10);
        String customerToken = registerCustomer();

        String key = "direct-idemp-key-1";
        String body1 = """
                {
                    "recipientName": "Nguyen Van A",
                    "recipientPhone": "0987654321",
                    "shippingAddress": "123 Cau Giay, Ha Noi",
                    "items": [{"productId": %d, "quantity": 2}]
                }
                """.formatted(productId);

        // First call
        var res1 = mvc.perform(post("/api/orders")
                .header("Authorization", "Bearer " + customerToken)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body1))
                .andExpect(status().isCreated())
                .andReturn();

        var json1 = payload(res1);
        long orderId1 = json1.path("id").asLong();
        String code1 = json1.path("orderCode").asText();
        assertThat(orderId1).isPositive();

        // Exactly 1 order in db, 1 idempotency record
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_idempotency WHERE request_key = ?", Integer.class, key)).isEqualTo(1);
        // Stock reduced by 2 (10 -> 8)
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId)).isEqualTo(8);

        // Second call with same key and same body
        var res2 = mvc.perform(post("/api/orders")
                .header("Authorization", "Bearer " + customerToken)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body1))
                .andExpect(status().isCreated())
                .andReturn();

        var json2 = payload(res2);
        assertThat(json2.path("id").asLong()).isEqualTo(orderId1);
        assertThat(json2.path("orderCode").asText()).isEqualTo(code1);

        // Still exactly 1 order in db and stock unchanged
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId)).isEqualTo(8);

        // Third call with same key but DIFFERENT body -> 409 CONFLICT
        String conflictingBody = """
                {
                    "recipientName": "Tran Van B",
                    "recipientPhone": "0987654321",
                    "shippingAddress": "456 Hoan Kiem, Ha Noi",
                    "items": [{"productId": %d, "quantity": 2}]
                }
                """.formatted(productId);

        var resConflict = mvc.perform(post("/api/orders")
                .header("Authorization", "Bearer " + customerToken)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(conflictingBody))
                .andExpect(status().isConflict())
                .andReturn();

        assertError(resConflict, 409, "IDEMPOTENCY_CONFLICT", "/api/orders");
        // Still 1 order in db
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
    }

    @Test
    void reusingKeyWithDifferentPayloadReturns409Conflict() throws Exception {
        String adminToken = admin();
        long productId = product(adminToken, 10);
        String customerToken = registerCustomer();
        String key = "conflict-idemp-key-1";
        String initialRequest = """
                {"recipientName":"Nguyen Van A","recipientPhone":"0987654321","shippingAddress":"123 Cau Giay",
                 "items":[{"productId":%d,"quantity":2}]}
                """.formatted(productId);
        mvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(initialRequest))
                .andExpect(status().isCreated());

        var response = mvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(initialRequest.replace("Nguyen Van A", "Tran Van B")))
                .andExpect(status().isConflict())
                .andReturn();

        assertError(response, 409, "IDEMPOTENCY_CONFLICT", "/api/orders");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
                .isEqualTo(8);
    }

    @Test
    void cartCheckoutWithIdempotencyKeyReplaysAndRejectsChangedRequest() throws Exception {
        String adminToken = admin();
        long productId = product(adminToken, 10);
        String customerToken = registerCustomer();
        mvc.perform(put("/api/cart/items/{productId}", productId)
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\":2}"))
                .andExpect(status().isOk());

        String body = """
                {"recipientName":"Nguyen Van A","recipientPhone":"0987654321","shippingAddress":"123 Cau Giay"}
                """;
        String key = "cart-checkout-key";
        var first = mvc.perform(post("/api/cart/checkout")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        long orderId = payload(first).path("id").asLong();

        var replay = mvc.perform(post("/api/cart/checkout")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "  " + key + "  ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(payload(replay).path("id").asLong()).isEqualTo(orderId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
                .isEqualTo(8);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements WHERE movement_type='SALE'",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items", Integer.class)).isZero();

        var changedRequest = mvc.perform(post("/api/cart/checkout")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("123 Cau Giay", "456 Hoan Kiem")))
                .andExpect(status().isConflict())
                .andReturn();
        assertError(changedRequest, 409, "IDEMPOTENCY_CONFLICT", "/api/cart/checkout");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
    }

    @Test
    void blankIdempotencyKeyReturns400InvalidRequest() throws Exception {
        String adminToken = admin();
        long productId = product(adminToken, 10);
        String customerToken = registerCustomer();
        String body = """
                {"recipientName":"Nguyen Van A","recipientPhone":"0987654321","shippingAddress":"123 Cau Giay",
                 "items":[{"productId":%d,"quantity":1}]}
                """.formatted(productId);

        var response = mvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andReturn();

        assertError(response, 400, "INVALID_REQUEST", "/api/orders");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
                .isEqualTo(10);
    }

    @Test
    void requestFingerprintDoesNotTreatDelimiterCharactersAsFieldBoundaries() throws Exception {
        String adminToken = admin();
        long productId = product(adminToken, 10);
        String customerToken = registerCustomer();
        String key = "delimiter-key";
        String body = """
                {"recipientName":"Nguyen Van A","recipientPhone":"090|x","shippingAddress":"addr",
                 "items":[{"productId":%d,"quantity":1}]}
                """.formatted(productId);
        mvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated());

        String ambiguousBody = """
                {"recipientName":"Nguyen Van A","recipientPhone":"090","shippingAddress":"x|addr",
                 "items":[{"productId":%d,"quantity":1}]}
                """.formatted(productId);
        var response = mvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ambiguousBody))
                .andExpect(status().isConflict())
                .andReturn();

        assertError(response, 409, "IDEMPOTENCY_CONFLICT", "/api/orders");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
                .isEqualTo(9);
    }
}
