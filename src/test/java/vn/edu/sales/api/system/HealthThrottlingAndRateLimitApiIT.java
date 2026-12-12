package vn.edu.sales.api.system;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import vn.edu.sales.application.port.out.EmailGatewayPort;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ResilienceTelemetryPort;
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;
import vn.edu.sales.application.port.out.SystemHealthPort;
import vn.edu.sales.application.port.out.ThrottlingTelemetryPort;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.integration.ProviderResilienceCoordinator;
import vn.edu.sales.infrastructure.persistence.InfrastructureHealthProbe;
import vn.edu.sales.infrastructure.security.LoadAwareThrottlingFilter;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration & Unit tests for Phase 3.8 (Load-Aware Hysteresis Throttling & Outbound Email Rate Limiting)
 * and Phase 3.9 (Process Liveness vs Role-Aware Readiness & Expanded Internal Telemetry).
 */
@SpringBootTest
@AutoConfigureMockMvc
class HealthThrottlingAndRateLimitApiIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RuntimeTelemetryPort runtimeTelemetry;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private ProviderResilienceCoordinator resilienceCoordinator;

    @Autowired
    private EmailGatewayPort emailGateway;

    @Autowired
    private LoadAwareThrottlingFilter throttlingFilter;

    @Autowired
    private UserRepository users;

    @Autowired
    private TokenProvider tokens;

    @Test
    void livenessProbeNeverExecutesSqlAndReadinessReportsReadyDegradedWhenSupplementaryProviderFails() throws Exception {
        long sqlBeforeLive = runtimeTelemetry.snapshot().sqlQueryCount();
        mockMvc.perform(get("/api/internal/health/live"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("LIVE"))
                .andExpect(jsonPath("$.processRole").value("API"));
        long sqlAfterLive = runtimeTelemetry.snapshot().sqlQueryCount();
        assertThat(sqlAfterLive).isEqualTo(sqlBeforeLive);

        // Normal readiness -> 200 READY
        resilienceCoordinator.resetAllMetricsAndBreakers();
        mockMvc.perform(get("/api/internal/health/ready"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ready").value(true))
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.dependencies.PRIMARY_DB").value("UP"));

        // Force Email & Shipping CircuitBreakers OPEN -> API must stay 200 READY_DEGRADED (never 503!)
        resilienceCoordinator.circuitBreaker(ProviderResilienceCoordinator.EMAIL).transitionToOpenState();
        resilienceCoordinator.circuitBreaker(ProviderResilienceCoordinator.SHIPPING).transitionToOpenState();
        try {
            mockMvc.perform(get("/api/internal/health/ready"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ready").value(true))
                    .andExpect(jsonPath("$.status").value("READY_DEGRADED"))
                    .andExpect(jsonPath("$.dependencies.EMAIL_PROVIDER").value("DEGRADED"))
                    .andExpect(jsonPath("$.dependencies.SHIPPING_PROVIDER").value("DEGRADED"));
        } finally {
            resilienceCoordinator.resetAllMetricsAndBreakers();
        }
    }

    @Test
    void roleAwareReadinessDistinguishesApiOutboxGracePeriodFromJobWorkerMandatoryBrokerAndStorage() throws Exception {
        MessagingOperationsPort offlineBrokerLowBacklog = mock(MessagingOperationsPort.class);
        when(offlineBrokerLowBacklog.snapshot()).thenReturn(new MessagingOperationsPort.MessagingTelemetrySnapshot(
                true, false, 12L, 100L, 0L, 100L, 1L, 90L, 0L, 0L, 0L, 0L, null, null, 50L
        ));
        ObjectStoragePort healthyS3 = mock(ObjectStoragePort.class);
        when(healthyS3.isHealthy()).thenReturn(true);

        // 1. API role with RabbitMQ DOWN but Outbox backlog (12) < maxSafeOutboxBacklog (100) -> 200 READY_DEGRADED
        InfrastructureHealthProbe apiProbe = new InfrastructureHealthProbe(
                dataSource, runtimeTelemetry, offlineBrokerLowBacklog, healthyS3, resilienceCoordinator,
                "api-1", true, false, true, "s3", 100L
        );
        SystemHealthPort.ReadinessReport apiReadyDegraded = apiProbe.checkReadiness();
        assertThat(apiReadyDegraded.processRole()).isEqualTo("API");
        assertThat(apiReadyDegraded.ready()).isTrue();
        assertThat(apiReadyDegraded.status()).isEqualTo("READY_DEGRADED");
        assertThat(apiReadyDegraded.dependencies().get("RABBITMQ")).isEqualTo("DOWN");

        // 2. JOB_WORKER role with RabbitMQ DOWN -> 503 NOT_READY (RabbitMQ is mandatory for worker!)
        InfrastructureHealthProbe workerProbe = new InfrastructureHealthProbe(
                dataSource, runtimeTelemetry, offlineBrokerLowBacklog, healthyS3, resilienceCoordinator,
                "worker-1", true, true, false, "s3", 100L
        );
        SystemHealthPort.ReadinessReport workerNotReady = workerProbe.checkReadiness();
        assertThat(workerNotReady.processRole()).isEqualTo("JOB_WORKER");
        assertThat(workerNotReady.ready()).isFalse();
        assertThat(workerNotReady.status()).isEqualTo("NOT_READY");

        // 3. API role when Primary DB fails -> 503 NOT_READY
        DataSource brokenDb = mock(DataSource.class);
        when(brokenDb.getConnection()).thenThrow(new SQLException("Primary DB unreachable"));
        InfrastructureHealthProbe brokenApiProbe = new InfrastructureHealthProbe(
                brokenDb, null, null, null, null,
                "api-1", false, false, false, "memory", 100L
        );
        SystemHealthPort.ReadinessReport dbDownReport = brokenApiProbe.checkReadiness();
        assertThat(dbDownReport.ready()).isFalse();
        assertThat(dbDownReport.status()).isEqualTo("NOT_READY");
        assertThat(dbDownReport.dependencies().get("PRIMARY_DB")).isEqualTo("DOWN");
    }

    @Test
    void loadAwareHysteresisThrottlingProtectsCoreCatalogWhileSheddingNonEssentialEndpointsWithoutFlapping() throws Exception {
        User admin = users.findByEmail("throttle-admin@example.test")
                .orElseGet(() -> users.save(new User(null, "throttle-admin@example.test", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null)));
        User customer = users.findByEmail("throttle-cust@example.test")
                .orElseGet(() -> users.save(new User(null, "throttle-cust@example.test", "hash", "Customer", Role.CUSTOMER, UserStatus.ACTIVE, null)));
        String adminToken = tokens.generate(admin.email(), Role.ADMIN);
        String customerToken = tokens.generate(customer.email(), Role.CUSTOMER);

        try {
            throttlingFilter.reconfigureForBenchmark(true, 4, 1, 4, 0, true);

            // Simulate load climbing to High threshold (4 active requests) -> transitions NORMAL -> SHEDDING
            assertThat(throttlingFilter.evaluateHysteresisState(2)).isFalse();
            assertThat(throttlingFilter.evaluateHysteresisState(4)).isTrue();
            assertThat(throttlingFilter.snapshot().state()).isEqualTo("SHEDDING");
            assertThat(throttlingFilter.snapshot().stateTransitionsCount()).isEqualTo(1L);

            // Hysteresis band (inFlight = 3, and inFlight = 2 > lowActiveRequests=1): MUST stay SHEDDING without flapping!
            assertThat(throttlingFilter.evaluateHysteresisState(3)).isTrue();
            assertThat(throttlingFilter.evaluateHysteresisState(2)).isTrue();
            assertThat(throttlingFilter.snapshot().stateTransitionsCount()).isEqualTo(1L);

            // Hold 1 synthetic background active permit so any incoming HTTP request sees currentInFlight == 2 (inside hysteresis band!)
            // Wait: use high=3, low=1, and test via direct filter / MockMvc while holding inFlight in band:
            // With high=4, low=1, let's verify hysteresis recovery when currentInFlight == 1 (<= lowActiveRequests=1):
            // First force high=4, low=2? No: if low=1 and 1 single MockMvc request enters, currentInFlight becomes 1 <= 1 (recovers!).
            // To test active shedding via MockMvc, set high=2, low=1 and run 2 concurrent requests OR set highDbWait=1?
            // Even cleaner: set highActive=2, lowActive=1, and trigger SHEDDING with evaluateHysteresisState(2),
            // then test evaluateHysteresisState(2) == true, AND via MockMvc with 2 concurrent threads!
            throttlingFilter.reconfigureForBenchmark(true, 2, 1, 4, 0, true);
            // Force state into SHEDDING at high=2, and keep low=1: when 2 requests run concurrently, currentInFlight >= 2 -> SHEDDING!
            // Also test deterministic single-thread shedding when activeJobs/inFlight triggers SHEDDING by setting high=2, low=1 and holding 1 concurrent request:
            java.util.concurrent.CountDownLatch holdInBand = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch enteredFilter = new java.util.concurrent.CountDownLatch(1);
            Thread holder = new Thread(() -> {
                try {
                    throttlingFilter.doFilter(
                            new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/products"),
                            new org.springframework.mock.web.MockHttpServletResponse(),
                            (req, res) -> {
                                enteredFilter.countDown();
                                try {
                                    holdInBand.await();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                    );
                } catch (Exception ignored) {
                }
            });
            holder.start();
            enteredFilter.await();

            try {
                // Now holder holds 1 in-flight request; the next request raises currentInFlight to 2 (>= highActive=2) -> SHEDDING!
                // 1. Deferrable report creation is shed fast with 503 SERVER_LOAD_SHEDDING + Retry-After: 5
                mockMvc.perform(post("/api/admin/report-jobs")
                                .header("Authorization", "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reportType\":\"REVENUE\",\"priority\":\"LOW\"}"))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(header().string("Retry-After", "5"))
                        .andExpect(jsonPath("$.code").value("SERVER_LOAD_SHEDDING"));

                // 2. Deferrable shipping fee quote is also shed fast with 503 SERVER_LOAD_SHEDDING
                mockMvc.perform(post("/api/orders/shipping-quotes")
                                .header("Authorization", "Bearer " + customerToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"shippingAddress\":\"123 Lê Duẩn, Đà Nẵng\",\"itemCount\":2,\"orderSubtotal\":250000}"))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.code").value("SERVER_LOAD_SHEDDING"));

                // 3. Core Catalog & Customer Order History STILL SUCCEED 100% during SHEDDING!
                mockMvc.perform(get("/api/products?page=0&size=5"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.items").isArray());

                mockMvc.perform(get("/api/orders/me?page=0&size=5")
                                .header("Authorization", "Bearer " + customerToken))
                        .andExpect(status().isOk());
            } finally {
                holdInBand.countDown();
                holder.join(3000);
            }

            // Now holder exited (0 active); next request has currentInFlight == 1 <= lowActive(1) -> recovers to NORMAL!
            mockMvc.perform(get("/api/products?page=0&size=2"))
                    .andExpect(status().isOk());
            ThrottlingTelemetryPort.ThrottlingSnapshot recovered = throttlingFilter.snapshot();
            assertThat(recovered.state()).isEqualTo("NORMAL");
            assertThat(recovered.shedNonEssentialCount()).isGreaterThanOrEqualTo(2L);
        } finally {
            throttlingFilter.reconfigureForBenchmark(true, 60, 25, 4, 0, true);
        }
    }

    @Test
    void outboundEmailRateLimiterPacesBurstUnderProvider20RpsQuotaWithZero429Errors() throws Exception {
        ConcurrentLinkedQueue<Long> windowTimestamps = new ConcurrentLinkedQueue<>();
        AtomicInteger acceptedCount = new AtomicInteger();
        AtomicInteger rejected429Count = new AtomicInteger();

        HttpServer quotaServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        quotaServer.createContext("/ext/email/v1/send", exchange -> {
            exchange.getRequestBody().readAllBytes();
            long nowMs = System.currentTimeMillis();
            int inWindow;
            synchronized (windowTimestamps) {
                while (!windowTimestamps.isEmpty() && nowMs - windowTimestamps.peek() >= 1000L) {
                    windowTimestamps.poll();
                }
                if (windowTimestamps.size() >= 20) {
                    rejected429Count.incrementAndGet();
                    byte[] body = "{\"error\":\"RATE_LIMITED\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.getResponseHeaders().add("Retry-After", "1");
                    exchange.sendResponseHeaders(429, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                    return;
                }
                windowTimestamps.add(nowMs);
                inWindow = windowTimestamps.size();
            }
            acceptedCount.incrementAndGet();
            byte[] ok = ("{\"message_id\":\"MSG-" + inWindow + "\",\"delivery_state\":\"ACCEPTED\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        quotaServer.setExecutor(Executors.newCachedThreadPool());
        quotaServer.start();

        String prevUrl = resilienceCoordinator.outboundBaseUrl();
        try {
            int port = quotaServer.getAddress().getPort();
            resilienceCoordinator.reconfigureOutboundTargetForBenchmark("http://127.0.0.1:" + port, "");
            resilienceCoordinator.reconfigureForBenchmark("R3", true, true, true);

            ExecutorService workers = Executors.newFixedThreadPool(4);
            try {
                List<Callable<EmailGatewayPort.EmailDispatchReceipt>> tasks = new ArrayList<>();
                for (int i = 0; i < 32; i++) {
                    final int idx = i;
                    tasks.add(() -> emailGateway.sendTransactionalEmail(
                            "customer" + idx + "@sales.edu.vn",
                            "Order Confirmation #" + idx,
                            "Thank you for your order!",
                            "RL-TEST-" + idx
                    ));
                }
                List<Future<EmailGatewayPort.EmailDispatchReceipt>> futures = workers.invokeAll(tasks);
                for (Future<EmailGatewayPort.EmailDispatchReceipt> f : futures) {
                    assertThat(f.get().providerMessageId()).isNotBlank();
                }
            } finally {
                workers.shutdownNow();
            }

            assertThat(acceptedCount.get()).isEqualTo(32);
            assertThat(rejected429Count.get()).isZero();
        } finally {
            resilienceCoordinator.reconfigureOutboundTargetForBenchmark(prevUrl, "");
            resilienceCoordinator.reconfigureForBenchmark("R3", true, true, true);
            quotaServer.stop(0);
        }
    }

    private String loginToken(String email, String password) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return json.path("accessToken").asText();
    }
}
