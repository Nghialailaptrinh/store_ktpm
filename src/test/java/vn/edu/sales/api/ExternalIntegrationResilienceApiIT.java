package vn.edu.sales.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.OrderService;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.integration.ProviderResilienceCoordinator;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Live External Provider Simulator integration test (NO HTTP mocking!) verifying Phase 3.5 & 3.6:
 *  - Anti-Corruption Layer end-to-end Shipping Quote, Idempotent Shipment creation, Payment charge,
 *    Payment Timeout -> UNKNOWN -> Reconciliation -> CONFIRMED (zero double charge), and Legacy Order Conflict detection.
 *  - Circuit Breaker 3-state lifecycle: CLOSED -> transient Retry recovery -> business decline ignored ->
 *    persistent failure -> OPEN (zero network calls sent while OPEN; Retry stops immediately) ->
 *    HALF_OPEN failed probe -> OPEN -> HALF_OPEN successful probe -> CLOSED.
 *  - Bulkhead isolation: slow Shipping flood hits bulkhead cap (`503 PROVIDER_BULKHEAD_FULL`) while
 *    Catalog, Cart, and COD Checkout succeed 100% without DB connection pool starvation.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ext-integration-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.messaging.enabled=false",
        "app.integration.enabled=true",
        "app.integration.base-url=http://127.0.0.1:18991",
        "app.integration.resilience-mode=R3",
        "app.integration.connect-timeout-ms=300",
        "app.integration.read-timeout-ms=350",
        "app.integration.retry.max-attempts=3",
        "app.integration.retry.initial-backoff-ms=40",
        "app.integration.circuit-breaker.sliding-window-size=6",
        "app.integration.circuit-breaker.minimum-calls=4",
        "app.integration.circuit-breaker.failure-rate-threshold=50.0",
        "app.integration.circuit-breaker.wait-open-ms=650",
        "app.integration.circuit-breaker.half-open-calls=2",
        "app.integration.bulkhead.shipping-max-concurrent=3",
        "app.integration.bulkhead.payment-max-concurrent=3",
        "app.integration.bulkhead.max-wait-ms=30"
})
@AutoConfigureMockMvc
class ExternalIntegrationResilienceApiIT {
    private static final int SIM_PORT = 18991;
    private static final String SIM_BASE = "http://127.0.0.1:" + SIM_PORT;
    private static final String CONTROL_TOKEN = "it-sim-secret-token";
    private static Process simulatorProcess;
    private static HttpClient rawHttp;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired OrderService orderService;
    @Autowired TokenProvider tokens;
    @Autowired ProviderResilienceCoordinator resilience;

    private User admin;
    private User alice;
    private User bob;
    private String adminToken;
    private String aliceToken;
    private String bobToken;
    private Product product;

    @BeforeAll
    static void startExternalSimulatorProcess() throws Exception {
        rawHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        String pythonExe = Path.of("C:\\Users\\admin\\AppData\\Local\\Python\\pythoncore-3.14-64\\python.exe").toFile().isFile()
                ? "C:\\Users\\admin\\AppData\\Local\\Python\\pythoncore-3.14-64\\python.exe"
                : "python";
        ProcessBuilder pb = new ProcessBuilder(
                pythonExe,
                Path.of("deploy", "simulator", "provider_simulator.py").toAbsolutePath().toString()
        );
        pb.environment().put("SIMULATOR_BIND_HOST", "127.0.0.1");
        pb.environment().put("SIMULATOR_PORT", String.valueOf(SIM_PORT));
        pb.environment().put("SIMULATOR_FAULT_CONTROL_ENABLED", "true");
        pb.environment().put("SIMULATOR_CONTROL_TOKEN", CONTROL_TOKEN);
        pb.redirectErrorStream(true);
        simulatorProcess = pb.start();

        long deadline = System.currentTimeMillis() + 10_000L;
        boolean ready = false;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> r = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(SIM_BASE + "/health")).GET().build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                if (r.statusCode() == 200) {
                    ready = true;
                    break;
                }
            } catch (Exception ignored) {
            }
            Thread.sleep(100L);
        }
        assertThat(ready).as("External Provider Simulator HTTP process started").isTrue();
    }

    @AfterAll
    static void stopExternalSimulatorProcess() {
        if (simulatorProcess != null) {
            simulatorProcess.destroyForcibly();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        controlSimulator(Map.of("reset", true));
        resilience.setResilienceMode("R3");
        resilience.setBulkheadIsolated(true);
        resilience.resetAllMetricsAndBreakers();

        for (String table : List.of(
                "legacy_order_imports", "shipments", "payments",
                "import_job_committed_skus", "import_job_row_errors", "background_jobs",
                "activity_audit_logs", "notifications", "consumer_aggregate_versions", "processed_events", "outbox_events",
                "product_images", "user_avatars", "upload_sessions",
                "order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users"
        )) {
            jdbc.update("DELETE FROM " + table);
        }

        admin = users.save(new User(null, "admin-int@example.test", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null));
        alice = users.save(new User(null, "alice-int@example.test", "hash", "Alice", Role.CUSTOMER, UserStatus.ACTIVE, null));
        bob = users.save(new User(null, "bob-int@example.test", "hash", "Bob", Role.CUSTOMER, UserStatus.ACTIVE, null));

        adminToken = "Bearer " + tokens.generate(admin.email(), Role.ADMIN);
        aliceToken = "Bearer " + tokens.generate(alice.email(), Role.CUSTOMER);
        bobToken = "Bearer " + tokens.generate(bob.email(), Role.CUSTOMER);

        product = products.save(new Product(
                null, "INT-SSD-01", "NVMe SSD 2TB", "PCIe 4.0",
                new BigDecimal("2500000.00"), 100, ProductStatus.ACTIVE, null
        ));
    }

    @Test
    void concurrentCustomersRetriesShareOneCharge() throws Exception {
        Order order = orderService.create(alice.email(), "Alice", "0901112222", "Hà Nội",
                List.of(new OrderService.CreateLine(product.id(), 1)));
        var start = new java.util.concurrent.CountDownLatch(1);
        try (ExecutorService clients = Executors.newFixedThreadPool(20)) {
            List<Future<JsonNode>> results = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                results.add(clients.submit(() -> {
                    start.await();
                    MvcResult result = mvc.perform(post("/api/orders/" + order.id() + "/payments")
                            .header("Authorization", aliceToken).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("paymentToken", "tok_ok"))))
                            .andExpect(status().isOk()).andReturn();
                    return json.readTree(result.getResponse().getContentAsString());
                }));
            }
            start.countDown();
            String paymentId = results.getFirst().get().path("paymentId").asText();
            for (Future<JsonNode> future : results) {
                assertThat(future.get().path("paymentId").asText()).isEqualTo(paymentId);
            }
        }
        assertThat(jdbc.queryForList("SELECT amount FROM payments WHERE order_id=? AND status='CONFIRMED'",
                BigDecimal.class, order.id())).singleElement().isEqualTo(order.totalAmount());
        assertThat(simulatorStats().path("stats").path("payment_calls").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_type='PaymentConfirmed'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void pendingAttemptSurvivesRetryAndMissingProviderRecord() throws Exception {
        Order order = orderService.create(alice.email(), "Alice", "0901112222", "Hà Nội",
                List.of(new OrderService.CreateLine(product.id(), 1)));
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO payments(payment_id, order_id, user_id, amount, status, idempotency_key)
                VALUES (?, ?, ?, ?, 'PENDING', ?)
                """, id, order.id(), alice.id(), order.totalAmount(), "PAY-" + id);
        String url = "/api/orders/" + order.id() + "/payments";
        for (String endpoint : List.of(url, url + "/reconcile")) {
            MvcResult result = mvc.perform(post(endpoint).header("Authorization", aliceToken)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("paymentToken", "tok_ok")))).andExpect(status().isOk()).andReturn();
            JsonNode payment = json.readTree(result.getResponse().getContentAsString());
            assertThat(payment.path("status").asText()).isEqualTo("PENDING");
            assertThat(payment.path("paymentId").asText()).isEqualTo(id);
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orderService.cancelMine(alice.email(), order.id()))
                .isInstanceOf(vn.edu.sales.domain.exception.BusinessConflictException.class);
        jdbc.update("UPDATE payments SET updated_at=? WHERE payment_id=?", java.sql.Timestamp.from(
                java.time.Instant.now().minusSeconds(180)), id);
        MvcResult resumed = mvc.perform(post(url).header("Authorization", aliceToken)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("paymentToken", "tok_ok"))))
                .andExpect(status().isOk()).andReturn();
        var recovered = json.readTree(resumed.getResponse().getContentAsString());
        assertThat(recovered.path("paymentId").asText()).isEqualTo(id);
        assertThat(recovered.path("idempotencyKey").asText()).isEqualTo("PAY-" + id);
        assertThat(recovered.path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payments WHERE order_id=?", Integer.class, order.id()))
                .isEqualTo(1);
    }

    @Test
    void verifiesCircuitBreakerThreeStatesTransientRetryZeroCallsWhileOpenAndBusinessDeclineIsolation() throws Exception {
        // 1. Normal call -> CLOSED, XU converted to VND (25000 + 5000 = 30000.00 VND for 2 items in Hanoi)
        MvcResult quoteOk = mvc.perform(post("/api/orders/shipping-quotes")
                        .header("Authorization", aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"destinationAddress\":\"144 Xuân Thủy, Hà Nội\",\"itemCount\":2}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode qJson = json.readTree(quoteOk.getResponse().getContentAsString());
        assertThat(qJson.get("feeVnd").decimalValue()).isEqualByComparingTo(new BigDecimal("30000.00"));
        assertThat(resilience.circuitBreaker(ProviderResilienceCoordinator.SHIPPING).getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);

        // 2. Transient failure (2 HTTP 503s then 200 OK) -> Retry recovers automatically!
        controlSimulator(Map.of("service", "shipping", "mode", "TRANSIENT_FAILURE", "transientFailures", 2));
        mvc.perform(post("/api/orders/shipping-quotes")
                        .header("Authorization", aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"destinationAddress\":\"Hà Nội\",\"itemCount\":1}"))
                .andExpect(status().isOk());

        // 3. Business payment decline (HTTP 422 CARD_DECLINED_BY_ISSUER) MUST NOT trip Circuit Breaker or retry!
        Order aliceOrder = orderService.create(
                alice.email(), "Alice", "0901112222", "Hà Nội",
                List.of(new OrderService.CreateLine(product.id(), 1))
        );
        int paymentCallsBeforeDecline = simulatorStats().path("stats").path("payment_calls").asInt();
        for (int i = 0; i < 6; i++) {
            MvcResult decRes = mvc.perform(post("/api/orders/" + aliceOrder.id() + "/payments")
                            .header("Authorization", aliceToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"paymentToken\":\"tok_decline\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(json.readTree(decRes.getResponse().getContentAsString()).get("status").asText())
                    .isEqualTo("FAILED");
        }
        int paymentCallsAfterDecline = simulatorStats().path("stats").path("payment_calls").asInt();
        // Exactly 1 HTTP call per decline attempt (ZERO retries on business decline!) and breaker remains CLOSED!
        assertThat(paymentCallsAfterDecline - paymentCallsBeforeDecline).isEqualTo(6);
        assertThat(resilience.circuitBreaker(ProviderResilienceCoordinator.PAYMENT).getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);

        // 4. Persistent failure on Shipping -> transitions CLOSED -> OPEN
        controlSimulator(Map.of("service", "shipping", "mode", "PERSISTENT_FAILURE"));
        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/api/orders/shipping-quotes")
                            .header("Authorization", aliceToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"destinationAddress\":\"Hà Nội\",\"itemCount\":1}"))
                    .andExpect(status().isServiceUnavailable());
        }
        assertThat(resilience.circuitBreaker(ProviderResilienceCoordinator.SHIPPING).getState())
                .isEqualTo(CircuitBreaker.State.OPEN);

        // 5. While OPEN -> ZERO network calls reach the provider, and Retry stops immediately!
        int shippingCallsWhileOpenBefore = simulatorStats().path("stats").path("shipping_calls").asInt();
        MvcResult openFastFail = mvc.perform(post("/api/orders/shipping-quotes")
                        .header("Authorization", aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"destinationAddress\":\"Hà Nội\",\"itemCount\":1}"))
                .andExpect(status().isServiceUnavailable())
                .andReturn();
        assertThat(json.readTree(openFastFail.getResponse().getContentAsString()).get("code").asText())
                .isEqualTo("PROVIDER_CIRCUIT_OPEN");
        int shippingCallsWhileOpenAfter = simulatorStats().path("stats").path("shipping_calls").asInt();
        assertThat(shippingCallsWhileOpenAfter).isEqualTo(shippingCallsWhileOpenBefore);

        // 6. Wait waitDurationInOpenState (650ms) -> HALF_OPEN; failed probe returns breaker to OPEN!
        Thread.sleep(750L);
        mvc.perform(post("/api/orders/shipping-quotes")
                        .header("Authorization", aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"destinationAddress\":\"Hà Nội\",\"itemCount\":1}"))
                .andExpect(status().isServiceUnavailable());
        assertThat(resilience.circuitBreaker(ProviderResilienceCoordinator.SHIPPING).getState())
                .isEqualTo(CircuitBreaker.State.OPEN);

        // 7. Wait again, restore provider to NORMAL -> HALF_OPEN probes succeed -> breaker returns to CLOSED!
        controlSimulator(Map.of("service", "shipping", "mode", "NORMAL"));
        Thread.sleep(750L);
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/orders/shipping-quotes")
                            .header("Authorization", aliceToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"destinationAddress\":\"Hà Nội\",\"itemCount\":1}"))
                    .andExpect(status().isOk());
        }
        assertThat(resilience.circuitBreaker(ProviderResilienceCoordinator.SHIPPING).getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void verifiesPaymentTimeoutMarksUnknownBlocksDuplicateChargeReconcilesToConfirmedAndPreventsDuplicateShipment() throws Exception {
        Order order = orderService.create(
                alice.email(), "Alice", "0901112222", "144 Xuân Thủy, Hà Nội",
                List.of(new OrderService.CreateLine(product.id(), 2))
        );

        // Bob cannot view or pay Alice's order (IDOR -> 404)
        mvc.perform(get("/api/orders/" + order.id() + "/fulfillment").header("Authorization", bobToken))
                .andExpect(status().isNotFound());

        // 1. Shipment creation + repeated sync is idempotent (same waybillCode, single shipment on provider)
        MvcResult shp1 = mvc.perform(post("/api/orders/" + order.id() + "/shipment")
                        .header("Authorization", aliceToken))
                .andExpect(status().isOk())
                .andReturn();
        MvcResult shp2 = mvc.perform(post("/api/orders/" + order.id() + "/shipment")
                        .header("Authorization", aliceToken))
                .andExpect(status().isOk())
                .andReturn();
        String waybill1 = json.readTree(shp1.getResponse().getContentAsString()).get("waybillCode").asText();
        String waybill2 = json.readTree(shp2.getResponse().getContentAsString()).get("waybillCode").asText();
        assertThat(waybill1).isNotBlank().isEqualTo(waybill2);

        // 2. Payment timeout -> provider settles charge before slow response, Store times out (350ms < 1000ms) -> UNKNOWN!
        controlSimulator(Map.of("service", "payment", "mode", "SLOW_RESPONSE", "delayMs", 1000));
        MvcResult timeoutPay = mvc.perform(post("/api/orders/" + order.id() + "/payments")
                        .header("Authorization", aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentToken\":\"tok_ok\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode unknownPay = json.readTree(timeoutPay.getResponse().getContentAsString());
        assertThat(unknownPay.get("status").asText()).isEqualTo("UNKNOWN");
        assertThat(unknownPay.get("amount").decimalValue()).isEqualByComparingTo(order.totalAmount());

        // 3. Attempting another payment while UNKNOWN is blocked with 409 Conflict (prevents double charge!)
        mvc.perform(post("/api/orders/" + order.id() + "/payments")
                        .header("Authorization", aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paymentToken\":\"tok_ok\"}"))
                .andExpect(status().isConflict());

        // 4. Reconcile resolves UNKNOWN -> CONFIRMED with exact provider transaction ID!
        controlSimulator(Map.of("service", "payment", "mode", "NORMAL"));
        MvcResult reconciled = mvc.perform(post("/api/orders/" + order.id() + "/payments/reconcile")
                        .header("Authorization", aliceToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode confirmedPay = json.readTree(reconciled.getResponse().getContentAsString());
        assertThat(confirmedPay.get("status").asText()).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_type='PaymentConfirmed'",
                Integer.class)).isEqualTo(1);
        assertThat(confirmedPay.get("providerTransactionId").asText()).startsWith("TX-");
    }

    @Test
    void verifiesBulkheadCapsSlowShippingWhileCatalogCartAndCodCheckoutRemainHealthyAndDetectsLegacyConflicts() throws Exception {
        // 1. Slow Shipping flood (10 concurrent calls vs bulkhead max=3, delay=900ms)
        controlSimulator(Map.of("service", "shipping", "mode", "SLOW_RESPONSE", "delayMs", 900));
        ExecutorService pool = Executors.newFixedThreadPool(14);
        try {
            List<Future<Integer>> shippingFutures = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                shippingFutures.add(pool.submit((Callable<Integer>) () ->
                        mvc.perform(post("/api/orders/shipping-quotes")
                                        .header("Authorization", aliceToken)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"destinationAddress\":\"Hà Nội\",\"itemCount\":1}"))
                                .andReturn().getResponse().getStatus()
                ));
            }
            // Give the 10 shipping calls 80ms so 3 hold bulkhead permits and 7 get rejected fast
            Thread.sleep(80L);

            // While Shipping is saturated/slow, Catalog, Cart, and COD Checkout MUST succeed cleanly!
            mvc.perform(get("/api/products")).andExpect(status().isOk());
            mvc.perform(put("/api/cart/items/" + product.id())
                            .header("Authorization", bobToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"quantity\":1}"))
                    .andExpect(status().isOk());
            MvcResult codCheckout = mvc.perform(post("/api/cart/checkout")
                            .header("Authorization", bobToken)
                            .header("Idempotency-Key", "idem-bh-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"recipientName\":\"Bob\",\"recipientPhone\":\"0909998888\",\"shippingAddress\":\"Đà Nẵng\"}"))
                    .andExpect(status().isCreated())
                    .andReturn();
            String liveStoreOrderCode = json.readTree(codCheckout.getResponse().getContentAsString()).get("orderCode").asText();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : shippingFutures) {
                statuses.add(f.get());
            }
            assertThat(statuses).contains(503);
            assertThat(resilience.snapshots().get(ProviderResilienceCoordinator.SHIPPING).bulkheadRejectedCount())
                    .isGreaterThan(0L);

            // 2. Legacy Order Lookup & Conflict Detection (Section VIII.5 & VIII.6)
            MvcResult leg1 = mvc.perform(post("/api/admin/integrations/legacy-orders/LEG-2025-0001/import")
                            .header("Authorization", adminToken))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(json.readTree(leg1.getResponse().getContentAsString()).get("mappedStatus").asText())
                    .isEqualTo("COMPLETED");

            // Mutating LEG-2025-0001 amount on legacy system -> conflict 409!
            controlSimulator(Map.of(
                    "service", "legacy",
                    "mode", "NORMAL",
                    "seedLegacyOrder", Map.of(
                            "MaDon", "LEG-2025-0001",
                            "KhachHang", Map.of("HoTen", "Nguyễn Văn Cũ", "DienThoai", "0912000111"),
                            "TongTien", "9999999",
                            "TrangThai", "HOAN_TAT",
                            "NguonHeThong", "LEGACY_SHOP_V1"
                    )
            ));
            mvc.perform(post("/api/admin/integrations/legacy-orders/LEG-2025-0001/import")
                            .header("Authorization", adminToken))
                    .andExpect(status().isConflict());

            // Legacy order colliding with live Store orderCode -> conflict 409 (never overwrites live Store order)!
            controlSimulator(Map.of(
                    "service", "legacy",
                    "mode", "NORMAL",
                    "seedLegacyOrder", Map.of(
                            "MaDon", liveStoreOrderCode,
                            "KhachHang", Map.of("HoTen", "Khách Trùng Mã", "DienThoai", "0900000000"),
                            "TongTien", "500000",
                            "TrangThai", "CHO_XU_LY",
                            "NguonHeThong", "LEGACY_SHOP_V1"
                    )
            ));
            mvc.perform(post("/api/admin/integrations/legacy-orders/" + liveStoreOrderCode + "/import")
                            .header("Authorization", adminToken))
                    .andExpect(status().isConflict());
        } finally {
            pool.shutdownNow();
        }
    }

    private void controlSimulator(Map<String, Object> body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(SIM_BASE + "/internal/fault-control"))
                .header("Content-Type", "application/json")
                .header("X-Sim-Control-Token", CONTROL_TOKEN)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = rawHttp.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
    }

    private JsonNode simulatorStats() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(SIM_BASE + "/internal/stats"))
                .header("X-Sim-Control-Token", CONTROL_TOKEN)
                .GET()
                .build();
        HttpResponse<String> resp = rawHttp.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        return json.readTree(resp.body());
    }
}
