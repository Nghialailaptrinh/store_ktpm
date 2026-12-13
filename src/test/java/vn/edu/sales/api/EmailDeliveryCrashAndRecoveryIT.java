package vn.edu.sales.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.sales.application.port.out.ProcessedEventStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.ExternalProviderUnavailableException;
import vn.edu.sales.domain.model.DomainEventEnvelope;
import vn.edu.sales.domain.model.OutboxEventRecord;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.integration.ProviderResilienceCoordinator;
import vn.edu.sales.infrastructure.messaging.DeliveryAcknowledgement;
import vn.edu.sales.infrastructure.messaging.NotificationEventSubscriber;
import vn.edu.sales.infrastructure.messaging.RabbitMessagingCoordinator;
import vn.edu.sales.infrastructure.messaging.RabbitTopologyConstants;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcOutboxEventStore;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Deterministic regression suite for F04.3 (Email Delivery Crash & Failure Recovery) against the
 * live External Provider Simulator HTTP process:
 *  - Notification transaction rollback emits zero notifications, zero EmailDeliveryRequested outbox rows, zero HTTP calls.
 *  - Crash after notification commit preserves durable EmailDeliveryRequested intent with stable NOTIF-EMAIL-{sourceEventId}.
 *  - Provider 429 rate-limit & timeout do NOT prematurely mark processed_events, allowing retry / DLQ redrive recovery.
 *  - Crash after provider accepts email (before processed_events or before AMQP ACK) & duplicate EmailDeliveryRequested
 *    deliveries never trigger duplicate emails at the provider.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:email-recovery-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.messaging.enabled=false",
        "app.integration.enabled=true",
        "app.integration.base-url=http://127.0.0.1:18992",
        "app.integration.resilience-mode=R3",
        "app.integration.connect-timeout-ms=300",
        "app.integration.read-timeout-ms=350",
        "app.integration.retry.max-attempts=2",
        "app.integration.retry.initial-backoff-ms=30",
        "app.integration.email-rate-limit.enabled=false"
})
class EmailDeliveryCrashAndRecoveryIT {
    private static final int SIM_PORT = 18992;
    private static final String SIM_BASE = "http://127.0.0.1:" + SIM_PORT;
    private static final String CONTROL_TOKEN = "email-it-sim-token";
    private static Process simulatorProcess;
    private static HttpClient rawHttp;

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired TransactionRunner transactions;
    @Autowired JdbcOutboxEventStore outboxStore;
    @Autowired ProcessedEventStore processedEvents;
    @Autowired NotificationEventSubscriber notificationSubscriber;
    @Autowired RabbitMessagingCoordinator coordinator;
    @Autowired ProviderResilienceCoordinator resilience;

    private User customer;

    @BeforeAll
    static void startSimulator() throws Exception {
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
        assertThat(ready).isTrue();
    }

    @AfterAll
    static void stopSimulator() {
        if (simulatorProcess != null) {
            simulatorProcess.destroyForcibly();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        controlSimulator(Map.of("reset", true));
        resilience.resetAllMetricsAndBreakers();
        for (String table : List.of(
                "activity_audit_logs", "notifications", "consumer_aggregate_versions", "processed_events", "outbox_events",
                "users"
        )) {
            jdbc.update("DELETE FROM " + table);
        }
        customer = users.save(new User(
                null, "buyer-email-" + UUID.randomUUID() + "@example.test",
                "hash", "Email Buyer", Role.CUSTOMER, UserStatus.ACTIVE, null
        ));
    }

    @Test
    void rollbackEmitsNothingWhileCommittedNotificationSurvives429TimeoutPreMarkCrashAndDuplicateDeliveries() throws Exception {
        String sourceOrderEventId = UUID.randomUUID().toString();
        DomainEventEnvelope orderCreated = new DomainEventEnvelope(
                sourceOrderEventId,
                "OrderCreated",
                1,
                "ORDER",
                "101",
                1L,
                Instant.now(),
                "corr-email-1",
                Map.of("orderId", 101L, "orderCode", "ORD-EMAIL-101", "userId", customer.id(), "totalAmount", "450000")
        );

        // 1. Notification transaction rollback -> ZERO notifications and ZERO EmailDeliveryRequested outbox rows!
        assertThatThrownBy(() -> transactions.execute(() -> {
            notificationSubscriber.processInTransaction(orderCreated);
            throw new IllegalStateException("Simulated DB failure mid-notification");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(outboxStore.countPendingOrProcessing()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class)).isZero();

        // 2. Notification commits, process crashes immediately after commit -> EmailDeliveryRequested is durable in Outbox!
        transactions.execute(() -> {
            notificationSubscriber.processInTransaction(orderCreated);
            return null;
        });
        List<OutboxEventRecord> claimed = outboxStore.claimBatchForPublishing("email-test", 10, Duration.ofSeconds(30));
        assertThat(claimed).hasSize(1);
        DomainEventEnvelope emailEnv = json.readValue(claimed.get(0).payloadJson(), DomainEventEnvelope.class);
        assertThat(emailEnv.eventType()).isEqualTo("EmailDeliveryRequested");
        assertThat(notificationSubscriber.requiresExternalCompletionBeforeProcessedMark(emailEnv)).isTrue();

        // 3. Provider returns HTTP 429 (RATE_LIMITED) & Timeout (SLOW_RESPONSE > 350ms) -> processed_events MUST remain FALSE!
        controlSimulator(Map.of("service", "email", "mode", "RATE_LIMITED"));
        assertThatThrownBy(() -> notificationSubscriber.afterCommitOutsideTransaction(emailEnv))
                .isInstanceOf(ExternalProviderUnavailableException.class);
        assertThat(processedEvents.isAlreadyProcessed(RabbitTopologyConstants.NOTIFICATION_QUEUE, emailEnv.eventId()))
                .isFalse();

        resilience.resetAllMetricsAndBreakers();
        controlSimulator(Map.of("service", "email", "mode", "SLOW_RESPONSE", "delayMs", 900));
        assertThatThrownBy(() -> notificationSubscriber.afterCommitOutsideTransaction(emailEnv))
                .isInstanceOf(ExternalProviderUnavailableException.class);
        assertThat(processedEvents.isAlreadyProcessed(RabbitTopologyConstants.NOTIFICATION_QUEUE, emailEnv.eventId()))
                .isFalse();

        // 4. Crash right AFTER provider accepts email (`200 OK`) BEFORE `processed_events` is marked!
        resilience.resetAllMetricsAndBreakers();
        controlSimulator(Map.of("service", "email", "mode", "NORMAL"));
        notificationSubscriber.afterCommitOutsideTransaction(emailEnv);
        assertThat(simulatorStats().path("stats").path("email_accepted").asInt()).isEqualTo(1);
        // Simulate crash before processed_events was written -> redelivery / DLQ redrive runs through coordinator handler!
        invokeCoordinatorDelivery(emailEnv);

        // Provider deduplicated via `NOTIF-EMAIL-{sourceEventId}` (`email_accepted` is STILL 1!) and processed_events is now TRUE!
        assertThat(simulatorStats().path("stats").path("email_accepted").asInt()).isEqualTo(1);
        assertThat(processedEvents.isAlreadyProcessed(RabbitTopologyConstants.NOTIFICATION_QUEUE, emailEnv.eventId()))
                .isTrue();

        // 5. Subsequent duplicate `EmailDeliveryRequested` delivery (or post-commit pre-ACK crash redelivery)
        // sees `isAlreadyProcessed == true` and does NOT even make an outbound HTTP call to the email provider!
        int callsBeforeDuplicate = simulatorStats().path("stats").path("email_calls").asInt();
        invokeCoordinatorDelivery(emailEnv);
        int callsAfterDuplicate = simulatorStats().path("stats").path("email_calls").asInt();
        assertThat(callsAfterDuplicate).isEqualTo(callsBeforeDuplicate);
        assertThat(simulatorStats().path("stats").path("email_accepted").asInt()).isEqualTo(1);
    }

    private void invokeCoordinatorDelivery(DomainEventEnvelope envelope) throws Exception {
        MessageProperties props = new MessageProperties();
        props.setDeliveryTag(1L);
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        Message msg = new Message(json.writeValueAsBytes(envelope), props);
        Channel mockChannel = Mockito.mock(Channel.class);

        Method m = RabbitMessagingCoordinator.class.getDeclaredMethod(
                "handleIncomingDelivery",
                String.class,
                vn.edu.sales.infrastructure.messaging.TransactionalEventSubscriber.class,
                Message.class,
                Channel.class
        );
        m.setAccessible(true);
        m.invoke(coordinator, RabbitTopologyConstants.NOTIFICATION_QUEUE, notificationSubscriber, msg, mockChannel);
        Mockito.verify(mockChannel).basicAck(1L, false);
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
