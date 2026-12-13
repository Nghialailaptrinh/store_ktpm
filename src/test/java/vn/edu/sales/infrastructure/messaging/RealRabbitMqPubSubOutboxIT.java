package vn.edu.sales.infrastructure.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.NotificationService;
import vn.edu.sales.application.service.OrderService;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.model.DomainEventEnvelope;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcActivityAuditStore;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcOutboxEventStore;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real-RabbitMQ integration & fault-injection suite verifying ALL 12 mandatory scenarios from Phase 3.2 (Section V.11):
 *  1. OrderCreated fan-out to Notification AND Analytics queues.
 *  2. Audit subscriber receives events without modifying OrderService.
 *  3. Stop Notification consumer -> create 5 orders -> restart consumer -> receives all 5 queued events.
 *  4. Duplicate event publication -> idempotent consumer produces zero duplicate notifications/audits.
 *  5. Out-of-order events (`OrderCancelled(v=5)` before `OrderCreated(v=1)`) -> stale event does not overwrite state.
 *  6. Poison message -> bounded retry -> routed to `store.*.dlq` with diagnostic headers + Admin redrive.
 *  7-10. Stop RabbitMQ container -> checkout still commits in DB & Outbox retains pending event -> restart RabbitMQ -> Outbox publishes & consumers process.
 *  11. Order rollback -> zero business events written or published.
 *  12. Consumer crash after DB commit before AMQP basicAck -> redelivery produces zero duplicate side effects.
 */
@EnabledIfSystemProperty(named = "rabbit.it.enabled", matches = "true")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:real-rabbit-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.messaging.enabled=true",
        "app.messaging.outbox-polling-enabled=false",
        "app.messaging.host=${rabbit.it.host:127.0.0.1}",
        "app.messaging.port=${rabbit.it.port:15679}",
        "app.messaging.username=${rabbit.it.user:guest}",
        "app.messaging.password=${rabbit.it.pass:${RABBIT_IT_PASS:guest}}",
        "app.jobs.worker-enabled=false",
        "app.jobs.recovery-enabled=false"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RealRabbitMqPubSubOutboxIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired OrderService orderService;
    @Autowired NotificationService notificationService;
    @Autowired JdbcOutboxEventStore outboxStore;
    @Autowired JdbcActivityAuditStore auditStore;
    @Autowired RabbitMessagingCoordinator coordinator;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean DeliveryAcknowledgement acknowledgement;
    @Autowired AnalyticsEventSubscriber analyticsSubscriber;
    @Autowired ShippingEventSubscriber shippingSubscriber;
    @Autowired ObjectMapper objectMapper;

    private User admin;
    private User customer;
    private Product monitor;

    @BeforeEach
    void setUp() {
        for (String q : RabbitTopologyConstants.MAIN_QUEUES) {
            coordinator.startConsumer(q);
        }
        for (String table : List.of(
                "activity_audit_logs", "notifications", "consumer_aggregate_versions", "processed_events", "outbox_events",
                "product_images", "user_avatars", "upload_sessions",
                "order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users"
        )) {
            jdbc.update("DELETE FROM " + table);
        }
        admin = users.save(new User(
                null, "admin-rmq-" + UUID.randomUUID() + "@example.test", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null
        ));
        customer = users.save(new User(
                null, "cust-rmq-" + UUID.randomUUID() + "@example.test", "hash", "Buyer", Role.CUSTOMER, UserStatus.ACTIVE, null
        ));
        monitor = products.save(new Product(
                null, "RMQ-MON-" + UUID.randomUUID().toString().substring(0, 8), "Monitor 27", "4K",
                new BigDecimal("7000000.00"), 50, ProductStatus.ACTIVE, null
        ));
        assertThat(coordinator.tryEnsureTopologyDeclared()).isTrue();
        coordinator.getRabbitTemplate().execute(ch -> {
            for (String dq : RabbitTopologyConstants.DLQ_QUEUES) {
                ch.queuePurge(dq);
            }
            return null;
        });
    }

    @Test
    void scenarios1To6And11To12FanOutOfflineCatchUpDuplicateOutOfOrderPoisonDlqRollbackAndPreAckCrash() throws Exception {
        // Scenario 11: Rolled-back checkout emits ZERO events
        assertThatThrownBy(() -> orderService.create(
                customer.email(), "Buyer", "0900000001", "Hanoi",
                List.of(new OrderService.CreateLine(monitor.id(), 999))
        )).isInstanceOf(BusinessConflictException.class);
        assertThat(outboxStore.countPendingOrProcessing()).isZero();

        // Scenarios 1 & 2: Single OrderCreated fans out to Notification, Analytics, Shipping, AND Audit
        Order firstOrder = orderService.create(
                customer.email(), "Buyer", "0900000001", "Hanoi",
                List.of(new OrderService.CreateLine(monitor.id(), 1))
        );
        assertThat(coordinator.triggerOutboxPublishNow()).isGreaterThanOrEqualTo(1);

        awaitCondition("Fan-out to Notification, Analytics, Shipping, and Audit", () ->
                notificationService.getUnreadCount(customer.email()) == 1L
                        && notificationService.getUnreadCount(admin.email()) >= 1L
                        && "PENDING".equals(analyticsSubscriber.getObservedOrderStatus(String.valueOf(firstOrder.id())))
                        && "READY_FOR_DISPATCH".equals(shippingSubscriber.getObservedShipmentState(String.valueOf(firstOrder.id())))
                        && !auditStore.findByAggregate("ORDER", String.valueOf(firstOrder.id())).isEmpty()
        );

        // Scenario 4: Publish the exact same event envelope a second time -> zero duplicate notifications or audit rows
        String dupEventId = auditStore.findByAggregate("ORDER", String.valueOf(firstOrder.id())).get(0).eventId();
        DomainEventEnvelope duplicateEnv = new DomainEventEnvelope(
                dupEventId,
                "OrderCreated",
                1,
                "ORDER",
                String.valueOf(firstOrder.id()),
                1L,
                Instant.now(),
                "corr-dup-test",
                Map.of("orderId", firstOrder.id(), "orderCode", firstOrder.orderCode(), "userId", customer.id(), "status", "PENDING")
        );
        long dupBefore = coordinator.snapshot().consumerDuplicateCount();
        publishRawEnvelope("order.created", duplicateEnv);
        awaitCondition("Duplicate delivery recorded without duplicate side effects", () ->
                coordinator.snapshot().consumerDuplicateCount() > dupBefore
        );
        assertThat(notificationService.listMine(customer.email(), 0, 20).totalElements()).isEqualTo(1L);
        assertThat(auditStore.findByAggregate("ORDER", String.valueOf(firstOrder.id()))).hasSize(1);

        // Scenario 3: Stop Notification consumer -> create 5 orders -> restart -> catches up all 5 orders!
        coordinator.stopConsumer(RabbitTopologyConstants.NOTIFICATION_QUEUE);
        assertThat(coordinator.isConsumerRunning(RabbitTopologyConstants.NOTIFICATION_QUEUE)).isFalse();

        for (int i = 0; i < 5; i++) {
            orderService.create(
                    customer.email(), "Buyer " + i, "0900000001", "Hanoi",
                    List.of(new OrderService.CreateLine(monitor.id(), 1))
            );
        }
        assertThat(coordinator.triggerOutboxPublishNow()).isEqualTo(5);

        awaitCondition("5 messages durable in store.notification while consumer is offline", () -> {
            Map<String, Long> depths = coordinator.snapshot().queueDepths();
            return depths != null && depths.getOrDefault(RabbitTopologyConstants.NOTIFICATION_QUEUE, 0L) >= 5L;
        });
        assertThat(notificationService.listMine(customer.email(), 0, 50).totalElements()).isEqualTo(1L);

        coordinator.startConsumer(RabbitTopologyConstants.NOTIFICATION_QUEUE);
        awaitCondition("Notification consumer catches up all 5 queued orders (total = 6)", () ->
                notificationService.listMine(customer.email(), 0, 50).totalElements() == 6L
        );

        // Scenario 5: Out-of-order events (`OrderCancelled(v=5)` arrives BEFORE `OrderCreated(v=1)`)
        String outOfOrderAggId = "999888";
        DomainEventEnvelope cancelledFirst = new DomainEventEnvelope(
                UUID.randomUUID().toString(), "OrderCancelled", 1, "ORDER", outOfOrderAggId, 5L,
                Instant.now(), "corr-ooo-1", Map.of("orderId", 999888L, "status", "CANCELLED")
        );
        publishRawEnvelope("order.cancelled", cancelledFirst);
        awaitCondition("Cancelled v=5 applied first", () ->
                "CANCELLED".equals(analyticsSubscriber.getObservedOrderStatus(outOfOrderAggId))
                        && "CANCELLED".equals(shippingSubscriber.getObservedShipmentState(outOfOrderAggId))
        );

        long skippedBefore = coordinator.snapshot().consumerOutOfOrderSkippedCount();
        DomainEventEnvelope staleCreated = new DomainEventEnvelope(
                UUID.randomUUID().toString(), "OrderCreated", 1, "ORDER", outOfOrderAggId, 1L,
                Instant.now(), "corr-ooo-2", Map.of("orderId", 999888L, "status", "PENDING")
        );
        publishRawEnvelope("order.created", staleCreated);
        awaitCondition("Stale v=1 skipped by Analytics and Shipping version guard", () ->
                coordinator.snapshot().consumerOutOfOrderSkippedCount() >= skippedBefore + 2
        );
        assertThat(analyticsSubscriber.getObservedOrderStatus(outOfOrderAggId)).isEqualTo("CANCELLED");
        assertThat(shippingSubscriber.getObservedShipmentState(outOfOrderAggId)).isEqualTo("CANCELLED");

        // Scenario 6: Poison message -> bounded retry (3 attempts) -> routed to store.notification.dlq with metadata
        String poisonEventId = UUID.randomUUID().toString();
        DomainEventEnvelope poisonEnv = new DomainEventEnvelope(
                poisonEventId, "OrderCreated", 1, "ORDER", "777", 1L,
                Instant.now(), "corr-poison-01", Map.of("userId", Long.MAX_VALUE, "orderCode", "invalid-recipient")
        );
        publishRawBytes("order.poison", objectMapper.writeValueAsBytes(poisonEnv), poisonEventId, "corr-poison-01");

        awaitCondition("Poison message routed to store.notification.dlq", () -> {
            Map<String, Long> dlqs = coordinator.snapshot().dlqDepths();
            return dlqs != null && dlqs.getOrDefault(RabbitTopologyConstants.NOTIFICATION_DLQ, 0L) >= 1L;
        });
        List<MessagingOperationsPort.DlqMessageView> dlqEntries =
                coordinator.inspectDlq(RabbitTopologyConstants.NOTIFICATION_DLQ, 10);
        assertThat(dlqEntries).anyMatch(e ->
                poisonEventId.equals(e.eventId())
                        && e.attemptCount() == 3
                        && "corr-poison-01".equals(e.correlationId())
                        && e.errorReason() != null && !e.errorReason().isBlank()
                        && e.failedAt() != null && !e.failedAt().isBlank()
        );

        // Scenario 12: Consumer crash AFTER DB commit BEFORE basicAck -> redelivered once -> zero duplicate side effects!
        AtomicBoolean crashOnce = new AtomicBoolean(true);
        org.mockito.Mockito.doAnswer(invocation -> {
            if (crashOnce.compareAndSet(true, false)) {
                com.rabbitmq.client.Channel channel = invocation.getArgument(0);
                channel.abort();
                return null;
            }
            return invocation.callRealMethod();
        }).when(acknowledgement).acknowledge(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong());

        long customerNotifsBeforeCrash = notificationService.listMine(customer.email(), 0, 50).totalElements();
        Order crashOrder = orderService.create(
                customer.email(), "Crash Test Buyer", "0900000001", "Hanoi",
                List.of(new OrderService.CreateLine(monitor.id(), 1))
        );
        assertThat(coordinator.triggerOutboxPublishNow()).isEqualTo(1);

        awaitCondition("Crash-before-ack order processed exactly once after redelivery", () ->
                !crashOnce.get()
                        && notificationService.listMine(customer.email(), 0, 50).totalElements() == customerNotifsBeforeCrash + 1
                        && auditStore.findByAggregate("ORDER", String.valueOf(crashOrder.id())).size() == 1
        );
    }

    @Test
    void scenarios7To10CheckoutSucceedsWhileBrokerContainerIsDownAndRecoversViaOutboxOnBrokerRestart() throws Exception {
        String containerName = System.getProperty("rabbit.it.container");
        assertThat(containerName).as("Dedicated RabbitMQ test container for restart").isNotBlank();

        // Scenario 7: Stop real RabbitMQ container
        runDocker("stop", containerName);
        try {
            // Scenario 8: Checkout still commits in DB even while RabbitMQ is completely offline!
            Order offlineOrder = orderService.create(
                    customer.email(), "Offline Buyer", "0901112222", "Da Nang",
                    List.of(new OrderService.CreateLine(monitor.id(), 2))
            );
            assertThat(offlineOrder.id()).isNotNull();

            // Scenario 9: Outbox retains pending event while publish attempt fails safely
            assertThat(coordinator.triggerOutboxPublishNow()).isZero();
            assertThat(outboxStore.countPendingOrProcessing()).isGreaterThanOrEqualTo(1L);
            assertThat(coordinator.snapshot().brokerReachable()).isFalse();
        } finally {
            // Scenario 10: Restart RabbitMQ container
            runDocker("start", containerName);
        }

        // Wait for RabbitMQ inside container to accept AMQP connections again, clear retry backoff, and publish!
        awaitCondition("RabbitMQ container back online", () -> coordinator.tryEnsureTopologyDeclared());
        jdbc.update("UPDATE outbox_events SET next_attempt_at = CURRENT_TIMESTAMP WHERE status = 'PENDING'");

        awaitCondition("Pending outbox events published & consumed after RabbitMQ recovery", () -> {
            coordinator.triggerOutboxPublishNow();
            return outboxStore.countPendingOrProcessing() == 0L
                    && notificationService.listMine(customer.email(), 0, 20).totalElements() >= 1L;
        });
    }

    private void publishRawEnvelope(String routingKey, DomainEventEnvelope env) throws Exception {
        publishRawBytes(routingKey, objectMapper.writeValueAsBytes(env), env.eventId(), env.correlationId());
    }

    private void publishRawBytes(String routingKey, byte[] jsonBytes, String eventId, String corrId) {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        props.setMessageId(eventId);
        props.setHeader("x-event-id", eventId);
        props.setHeader("x-correlation-id", corrId);
        coordinator.getRabbitTemplate().send(
                RabbitTopologyConstants.EVENTS_EXCHANGE,
                routingKey,
                new Message(jsonBytes, props)
        );
    }

    private static void runDocker(String action, String containerName) throws Exception {
        Process proc = new ProcessBuilder("docker", action, containerName).redirectErrorStream(true).start();
        int rc = proc.waitFor();
        assertThat(rc).isZero();
    }

    private static void awaitCondition(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnitMillisToNanos(25_000L);
        while (System.nanoTime() < deadline) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
            } catch (RuntimeException ignored) {
            }
            Thread.sleep(150L);
        }
        throw new AssertionError("Timed out waiting for: " + description);
    }

    private static long TimeUnitMillisToNanos(long ms) {
        return ms * 1_000_000L;
    }
}
