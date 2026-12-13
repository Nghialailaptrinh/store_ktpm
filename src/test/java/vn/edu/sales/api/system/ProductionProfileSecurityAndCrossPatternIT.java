package vn.edu.sales.api.system;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.api.order.BenchmarkSyncCheckoutEndpoint;
import vn.edu.sales.api.product.BenchmarkImageTransferEndpoint;
import vn.edu.sales.api.product.BenchmarkSyncJobEndpoint;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.OrderCommandService;
import vn.edu.sales.application.service.OrderService;
import vn.edu.sales.application.service.ProductImageService;
import vn.edu.sales.domain.exception.ForbiddenOperationException;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.integration.EmailAclAdapter;
import vn.edu.sales.infrastructure.integration.ProviderHttpTransport;
import vn.edu.sales.infrastructure.integration.ProviderResilienceCoordinator;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Regression suite for F08, F09, and F11:
 *  - Default production profile disables all benchmark-only endpoints & direct-transfer upload paths.
 *  - Outbound email rate limiting divides global provider quota across competing consumer instances (F09.3).
 *  - Cross-user ownership (Upload Intent, Avatar, Order, Admin RBAC) and concurrent Valet Key completion safety (F09.7, F11.5).
 */
@SpringBootTest
@AutoConfigureMockMvc
class ProductionProfileSecurityAndCrossPatternIT {

    private static final byte[] VALID_1X1_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    );

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository users;

    @Autowired
    private ProductRepository products;

    @Autowired
    private TokenProvider tokens;

    @Autowired
    private ProductImageService productImageService;

    @Autowired
    private ObjectStoragePort objectStorage;

    @Autowired
    private OrderCommandService orderCommands;

    @Test
    void defaultProductionProfileExcludesAllBenchmarkEndpointsEvenForAuthenticatedAdmin() throws Exception {
        assertThat(context.getBeansOfType(BenchmarkSyncCheckoutEndpoint.class)).isEmpty();
        assertThat(context.getBeansOfType(BenchmarkImageTransferEndpoint.class)).isEmpty();
        assertThat(context.getBeansOfType(BenchmarkSyncJobEndpoint.class)).isEmpty();
        assertThat(context.getBeansOfType(BenchmarkResilienceControlEndpoint.class)).isEmpty();

        User admin = ensureUser("sec-prod-admin@example.test", Role.ADMIN);
        User customer = ensureUser("sec-prod-cust@example.test", Role.CUSTOMER);
        String adminJwt = tokens.generate(admin.email(), Role.ADMIN);
        String customerJwt = tokens.generate(customer.email(), Role.CUSTOMER);

        // Because BenchmarkSyncCheckoutEndpoint (@PostMapping("/api/orders/benchmark-sync")) is unregistered,
        // Spring MVC matches only OrderController's @GetMapping("/api/orders/{id}") and rejects POST with 405.
        mockMvc.perform(post("/api/orders/benchmark-sync")
                        .header("Authorization", "Bearer " + customerJwt)
                        .header("Idempotency-Key", "bm-disabled-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"recipientName\":\"A\",\"recipientPhone\":\"0901234567\",\"shippingAddress\":\"HN\",\"items\":[{\"productId\":1,\"quantity\":1}]}"))
                .andExpect(status().isMethodNotAllowed());

        mockMvc.perform(multipart("/api/internal/benchmark/products/1/images/multipart")
                        .file(new MockMultipartFile("file", "t.png", "image/png", VALID_1X1_PNG))
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/admin/benchmark-sync/report")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reportType\":\"REVENUE\",\"priority\":\"LOW\"}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/admin/benchmark-resilience/configure")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resilienceMode\":\"R0\"}"))
                .andExpect(status().isNotFound());

        Product seeded = ensureProduct("SEC-BM-" + UUID.randomUUID().toString().substring(0, 8));
        assertThatThrownBy(() -> productImageService.benchmarkDirectTransferUpload(
                admin.email(), seeded.id(), "probe.png", "image/png", VALID_1X1_PNG
        )).isInstanceOf(ForbiddenOperationException.class);
    }

    @Test
    void competingConsumerWorkersPartitionOutboundEmailQuotaBelowProviderLimit() throws Exception {
        ConcurrentLinkedQueue<Long> arrivalNanos = new ConcurrentLinkedQueue<>();
        HttpServer stubProvider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubProvider.createContext("/ext/email/v1/send", exchange -> {
            arrivalNanos.add(System.nanoTime());
            byte[] resp = "{\"message_id\":\"MSG-OK\",\"delivery_state\":\"ACCEPTED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        stubProvider.start();
        String baseUrl = "http://127.0.0.1:" + stubProvider.getAddress().getPort();

        try {
            // Global provider limit = 20 req/s; configured budget = 18 req/s partitioned across 4 competing workers -> 4 req/s each (16 req/s aggregate)
            List<EmailAclAdapter> workerAdapters = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                ProviderHttpTransport transport = new ProviderHttpTransport(
                        baseUrl, "sim-key", Duration.ofMillis(500), Duration.ofMillis(900), objectMapper
                );
                ProviderResilienceCoordinator coord = new ProviderResilienceCoordinator(
                        "R3", true, true, 2, 50L, 10, 6, 50.0f, 2000L, 2,
                        6, 6, 8, 40L, 18, 4, 4000L
                );
                coord.attachTransport(transport);
                assertThat(coord.effectivePerInstanceEmailRateLimitRps()).isEqualTo(4);
                workerAdapters.add(new EmailAclAdapter(transport, coord));
            }

            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Callable<Void>> tasks = new ArrayList<>();
                for (int i = 0; i < 24; i++) {
                    final int idx = i;
                    final EmailAclAdapter adapter = workerAdapters.get(idx % workerAdapters.size());
                    tasks.add(() -> {
                        adapter.sendTransactionalEmail(
                                "buyer" + idx + "@example.test",
                                "Order Notification",
                                "Body",
                                "NOTIF-EMAIL-PART-" + idx
                        );
                        return null;
                    });
                }
                for (Future<Void> f : pool.invokeAll(tasks)) {
                    f.get(10, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            List<Long> sorted = arrivalNanos.stream().sorted().toList();
            assertThat(sorted).hasSize(24);
            long oneSecondNanos = 1_000_000_000L;
            int maxInAnyOneSecondWindow = 0;
            for (int i = 0; i < sorted.size(); i++) {
                long winStart = sorted.get(i);
                int count = 0;
                for (int j = i; j < sorted.size() && (sorted.get(j) - winStart) < oneSecondNanos; j++) {
                    count++;
                }
                maxInAnyOneSecondWindow = Math.max(maxInAnyOneSecondWindow, count);
            }
            // Aggregate burst across all 4 workers must stay strictly <= 20 req/s provider limit!
            assertThat(maxInAnyOneSecondWindow).isLessThanOrEqualTo(20);
        } finally {
            stubProvider.stop(0);
        }
    }

    @Test
    void enforcesCrossUserOwnershipAndConcurrentValetKeyCompletionSafety() throws Exception {
        User adminA = ensureUser("valet-admin-a@example.test", Role.ADMIN);
        User adminB = ensureUser("valet-admin-b@example.test", Role.ADMIN);
        User customerA = ensureUser("sec-cust-a@example.test", Role.CUSTOMER);
        User customerB = ensureUser("sec-cust-b@example.test", Role.CUSTOMER);
        String customerBJwt = tokens.generate(customerB.email(), Role.CUSTOMER);

        Product product = ensureProduct("SEC-VALET-" + UUID.randomUUID().toString().substring(0, 8));

        // 1. Customer cannot access Admin endpoints (403)
        mockMvc.perform(get("/api/admin/jobs").header("Authorization", "Bearer " + customerBJwt))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/products/" + product.id() + "/inventory")
                        .header("Authorization", "Bearer " + customerBJwt))
                .andExpect(status().isForbidden());

        // 2. Order ownership: Customer B cannot read or cancel Customer A's order (404)
        Order orderA = orderCommands.createDirect(
                new OrderCommandService.DirectOrderRequest(
                        customerA.email(),
                        "Customer A",
                        "0901112222",
                        "123 Nguyen Trai, HN",
                        List.of(new OrderService.CreateLine(product.id(), 1))
                ),
                "sec-ord-" + UUID.randomUUID()
        );
        mockMvc.perform(get("/api/orders/" + orderA.id()).header("Authorization", "Bearer " + customerBJwt))
                .andExpect(status().isNotFound());
        mockMvc.perform(patch("/api/orders/" + orderA.id() + "/cancel").header("Authorization", "Bearer " + customerBJwt))
                .andExpect(status().isNotFound());

        // 3. Upload Intent ownership: Admin B cannot complete Admin A's upload session
        ProductImageService.UploadIntentResult intent = productImageService.createProductUploadIntent(
                adminA.email(), product.id(), "keyboard.png", "image/png", VALID_1X1_PNG.length
        );
        objectStorage.putObject("store-staging", intent.objectKey(), "image/png", VALID_1X1_PNG);

        assertThatThrownBy(() -> productImageService.completeProductUpload(
                adminB.email(), product.id(), intent.imageId(), true, 0
        )).isInstanceOf(ForbiddenOperationException.class);

        // 4. Concurrent Valet Key completion by owner Admin A: produces 1 image row & cleans up losing candidate copy
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            Callable<ProductImageService.ProductImageView> completeCall = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return productImageService.completeProductUpload(
                        adminA.email(), product.id(), intent.imageId(), true, 0
                );
            };
            Future<ProductImageService.ProductImageView> f1 = exec.submit(completeCall);
            Future<ProductImageService.ProductImageView> f2 = exec.submit(completeCall);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            ProductImageService.ProductImageView v1 = f1.get(10, TimeUnit.SECONDS);
            ProductImageService.ProductImageView v2 = f2.get(10, TimeUnit.SECONDS);
            assertThat(v1.imageId()).isEqualTo(intent.imageId());
            assertThat(v2.imageId()).isEqualTo(intent.imageId());
            assertThat(v1.objectKey()).isEqualTo(v2.objectKey());
            assertThat(productImageService.listPublicProductImages(product.id())).hasSize(1);
            assertThat(objectStorage.headObject("store-staging", intent.objectKey())).isEmpty();
            assertThat(objectStorage.headObject("store-media", v1.objectKey())).isPresent();
        } finally {
            exec.shutdownNow();
        }
    }

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private vn.edu.sales.application.port.out.ProductImageStore imageStore;

    @Test
    void delayedCompletionReadsCommittedWinnerAfterStagingCleanup() {
        var admin = ensureUser("late-owner@example.test", Role.ADMIN);
        var product = ensureProduct("LATE-COMPLETE");
        var intent = productImageService.createProductUploadIntent(
                admin.email(), product.id(), "photo.png", "image/png", VALID_1X1_PNG.length);
        objectStorage.putObject("store-staging", intent.objectKey(), "image/png", VALID_1X1_PNG);
        var pending = imageStore.findUploadSession(intent.imageId());
        var winner = productImageService.completeProductUpload(admin.email(), product.id(), intent.imageId(), true, 0);
        assertThat(objectStorage.headObject("store-staging", intent.objectKey())).isEmpty();
        // First read happened before the winning commit. All later reads go to the real store.
        org.mockito.Mockito.doReturn(pending).doCallRealMethod().when(imageStore).findUploadSession(intent.imageId());
        assertThat(productImageService.completeProductUpload(admin.email(), product.id(), intent.imageId(), true, 0)
                .objectKey()).isEqualTo(winner.objectKey());
        assertThat(productImageService.listPublicProductImages(product.id())).hasSize(1);

        var avatar = productImageService.createAvatarUploadIntent(
                admin.email(), "avatar.png", "image/png", VALID_1X1_PNG.length);
        objectStorage.putObject("store-staging", avatar.objectKey(), "image/png", VALID_1X1_PNG);
        var avatarPending = imageStore.findUploadSession(avatar.imageId());
        var saved = productImageService.completeAvatarUpload(admin.email(), avatar.imageId());
        assertThat(objectStorage.headObject("store-staging", avatar.objectKey())).isEmpty();
        org.mockito.Mockito.doReturn(avatarPending).doCallRealMethod().when(imageStore).findUploadSession(avatar.imageId());
        assertThat(productImageService.completeAvatarUpload(admin.email(), avatar.imageId()).objectKey())
                .isEqualTo(saved.objectKey());
    }

    private User ensureUser(String email, Role role) {
        return users.findByEmail(email)
                .orElseGet(() -> users.save(new User(null, email, "hash", "Test " + role, role, UserStatus.ACTIVE, null)));
    }

    private Product ensureProduct(String sku) {
        return products.save(new Product(
                null, sku, "Security Product " + sku, "Desc", new BigDecimal("150000"), 20, ProductStatus.ACTIVE, null
        ));
    }
}
