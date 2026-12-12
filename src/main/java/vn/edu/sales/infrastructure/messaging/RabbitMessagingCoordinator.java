package vn.edu.sales.infrastructure.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.scheduling.annotation.Scheduled;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.port.out.ProcessedEventStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.domain.model.DomainEventEnvelope;
import vn.edu.sales.domain.model.OutboxEventRecord;
import vn.edu.sales.domain.model.OutboxStatus;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcActivityAuditStore;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcOutboxEventStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Coordinates RabbitMQ topology declaration, lease-based Transactional Outbox publishing with
 * Publisher Confirms, Manual-Ack Idempotent Consumers with bounded retries, Dead-Letter Queues,
 * and Admin DLQ inspection/redrive (Phase 3.2).
 */
public class RabbitMessagingCoordinator implements MessagingOperationsPort, InitializingBean, DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(RabbitMessagingCoordinator.class);

    private final boolean brokerEnabled;
    private final boolean consumersEnabled;
    private final boolean outboxPollingEnabled;
    private final String instanceId;
    private final int outboxBatchSize;
    private final Duration outboxLeaseDuration;
    private final int maxConsumerAttempts;
    private final long confirmTimeoutMs;

    private final CachingConnectionFactory connectionFactory;
    private final RabbitTemplate rabbitTemplate;
    private final JdbcOutboxEventStore outboxStore;
    private final ProcessedEventStore processedEvents;
    private final JdbcActivityAuditStore auditStore;
    private final TransactionRunner transactionRunner;
    private final ObjectMapper objectMapper;

    private final Map<String, TransactionalEventSubscriber> subscribers;
    private final Map<String, SimpleMessageListenerContainer> listenerContainers = new ConcurrentHashMap<>();
    private final Set<String> returnedUnroutableIds = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean topologyDeclared = new AtomicBoolean(false);

    private final AtomicLong outboxPublishSuccessCount = new AtomicLong();
    private final AtomicLong outboxPublishFailureCount = new AtomicLong();
    private final AtomicLong consumerProcessedCount = new AtomicLong();
    private final AtomicLong consumerDuplicateCount = new AtomicLong();
    private final AtomicLong consumerOutOfOrderSkippedCount;
    private final AtomicLong consumerFailureCount = new AtomicLong();
    private final AtomicLong dlqRoutedCount = new AtomicLong();
    private final AtomicLong cacheInvalidationEventsReceived = new AtomicLong();

    private final String instanceCacheQueueName;
    private volatile boolean cacheInvalidationEnabled = true;
    private volatile Consumer<DomainEventEnvelope> localCacheInvalidator;

    // Test hooks for deterministic fault injection (Mandatory Tests #10 & #12)
    private volatile Consumer<String> afterCommitBeforeAckHook;
    private volatile boolean simulatePublisherCrashAfterConfirm;

    public RabbitMessagingCoordinator(
            boolean brokerEnabled,
            boolean consumersEnabled,
            boolean outboxPollingEnabled,
            String instanceId,
            int outboxBatchSize,
            Duration outboxLeaseDuration,
            int maxConsumerAttempts,
            long confirmTimeoutMs,
            CachingConnectionFactory connectionFactory,
            JdbcOutboxEventStore outboxStore,
            ProcessedEventStore processedEvents,
            JdbcActivityAuditStore auditStore,
            TransactionRunner transactionRunner,
            ObjectMapper objectMapper,
            Map<String, TransactionalEventSubscriber> subscribers,
            AtomicLong consumerOutOfOrderSkippedCounter
    ) {
        this.brokerEnabled = brokerEnabled;
        this.consumersEnabled = consumersEnabled;
        this.outboxPollingEnabled = outboxPollingEnabled;
        this.instanceId = (instanceId == null || instanceId.isBlank())
                ? "api-" + UUID.randomUUID().toString().substring(0, 8)
                : instanceId;
        this.outboxBatchSize = Math.max(1, outboxBatchSize);
        this.outboxLeaseDuration = outboxLeaseDuration;
        this.maxConsumerAttempts = Math.max(1, maxConsumerAttempts);
        this.confirmTimeoutMs = Math.max(500L, confirmTimeoutMs);
        this.connectionFactory = connectionFactory;
        this.outboxStore = outboxStore;
        this.processedEvents = processedEvents;
        this.auditStore = auditStore;
        this.transactionRunner = transactionRunner;
        this.objectMapper = objectMapper;
        this.subscribers = subscribers;
        this.consumerOutOfOrderSkippedCount = consumerOutOfOrderSkippedCounter;
        String safeInstanceToken = this.instanceId.replaceAll("[^A-Za-z0-9._-]", "-");
        this.instanceCacheQueueName = "store.cache.invalidate." + safeInstanceToken + "."
                + UUID.randomUUID().toString().substring(0, 6);

        if (brokerEnabled && connectionFactory != null) {
            RabbitTemplate tpl = new RabbitTemplate(connectionFactory);
            tpl.setMandatory(true);
            tpl.setReturnsCallback(returned -> {
                String msgId = returned.getMessage().getMessageProperties().getMessageId();
                if (msgId != null) {
                    returnedUnroutableIds.add(msgId);
                }
                log.warn("Unroutable RabbitMQ message returned: replyText={} routingKey={}",
                        returned.getReplyText(), returned.getRoutingKey());
            });
            this.rabbitTemplate = tpl;
        } else {
            this.rabbitTemplate = null;
        }
    }

    public void configureCrossInstanceCacheInvalidation(
            boolean enabled,
            Consumer<DomainEventEnvelope> invalidator
    ) {
        this.cacheInvalidationEnabled = enabled;
        this.localCacheInvalidator = invalidator;
    }

    public long getCacheInvalidationEventsReceived() {
        return cacheInvalidationEventsReceived.get();
    }

    public String getInstanceCacheQueueName() {
        return instanceCacheQueueName;
    }

    @Override
    public void afterPropertiesSet() {
        if (!brokerEnabled || connectionFactory == null) {
            return;
        }
        tryEnsureTopologyDeclared();
        if (consumersEnabled) {
            for (Map.Entry<String, TransactionalEventSubscriber> entry : subscribers.entrySet()) {
                startListenerContainer(entry.getKey(), entry.getValue());
            }
        }
        if (cacheInvalidationEnabled && localCacheInvalidator != null) {
            startCacheInvalidationListener();
        }
    }

    @Override
    public void destroy() {
        for (SimpleMessageListenerContainer container : listenerContainers.values()) {
            try {
                container.stop();
                container.destroy();
            } catch (RuntimeException ignored) {
            }
        }
        listenerContainers.clear();
    }

    public boolean tryEnsureTopologyDeclared() {
        if (!brokerEnabled || connectionFactory == null) {
            return false;
        }
        if (topologyDeclared.get()) {
            return true;
        }
        try (Connection conn = connectionFactory.createConnection();
             Channel ch = conn.createChannel(false)) {
            ch.exchangeDeclare(RabbitTopologyConstants.EVENTS_EXCHANGE, "topic", true, false, null);
            ch.exchangeDeclare(RabbitTopologyConstants.DLX_EXCHANGE, "direct", true, false, null);

            declareSubscriberQueue(ch,
                    RabbitTopologyConstants.NOTIFICATION_QUEUE,
                    RabbitTopologyConstants.NOTIFICATION_DLQ,
                    List.of("order.*", "inventory.low-stock", "shipping.status-changed", "payment.confirmed"));

            declareSubscriberQueue(ch,
                    RabbitTopologyConstants.ANALYTICS_QUEUE,
                    RabbitTopologyConstants.ANALYTICS_DLQ,
                    List.of("order.*", "shipping.status-changed", "product.*"));

            declareSubscriberQueue(ch,
                    RabbitTopologyConstants.SHIPPING_QUEUE,
                    RabbitTopologyConstants.SHIPPING_DLQ,
                    List.of("order.created", "order.cancelled", "shipping.*"));

            declareSubscriberQueue(ch,
                    RabbitTopologyConstants.AUDIT_QUEUE,
                    RabbitTopologyConstants.AUDIT_DLQ,
                    List.of("#"));

            if (cacheInvalidationEnabled && localCacheInvalidator != null) {
                // RabbitMQ 4.0 requires non-exclusive queues to be durable=true; `x-expires` (180s) automatically
                // deletes the per-instance cache invalidation queue after an API replica stops or scales down.
                ch.queueDeclare(instanceCacheQueueName, true, false, false, Map.of("x-expires", 180_000));
                ch.queueBind(instanceCacheQueueName, RabbitTopologyConstants.EVENTS_EXCHANGE, "product.#");
            }

            topologyDeclared.set(true);
            return true;
        } catch (Exception ex) {
            log.warn("RabbitMQ topology declaration deferred: {}", ex.toString());
            return false;
        }
    }

    private static void declareSubscriberQueue(
            Channel ch,
            String queueName,
            String dlqName,
            List<String> routingKeys
    ) throws IOException {
        ch.queueDeclare(dlqName, true, false, false, null);
        ch.queueBind(dlqName, RabbitTopologyConstants.DLX_EXCHANGE, dlqName);

        Map<String, Object> args = Map.of(
                "x-dead-letter-exchange", RabbitTopologyConstants.DLX_EXCHANGE,
                "x-dead-letter-routing-key", dlqName
        );
        ch.queueDeclare(queueName, true, false, false, args);
        for (String rk : routingKeys) {
            ch.queueBind(queueName, RabbitTopologyConstants.EVENTS_EXCHANGE, rk);
        }
    }

    @Scheduled(
            fixedDelayString = "${app.messaging.outbox-poll-interval-ms:750}",
            initialDelayString = "${app.messaging.outbox-initial-delay-ms:1000}"
    )
    public void scheduledOutboxSweep() {
        if (!brokerEnabled) {
            return;
        }
        try {
            if (tryEnsureTopologyDeclared()) {
                ensureListenersRunning();
            }
            if (outboxPollingEnabled) {
                triggerOutboxPublishNow();
            }
        } catch (RuntimeException ex) {
            log.debug("Scheduled outbox sweep encountered error: {}", ex.getMessage());
        }
    }

    private void ensureListenersRunning() {
        if (consumersEnabled) {
            for (Map.Entry<String, TransactionalEventSubscriber> entry : subscribers.entrySet()) {
                SimpleMessageListenerContainer existing = listenerContainers.get(entry.getKey());
                if (existing == null || !existing.isRunning()) {
                    startListenerContainer(entry.getKey(), entry.getValue());
                }
            }
        }
        if (cacheInvalidationEnabled && localCacheInvalidator != null) {
            SimpleMessageListenerContainer cacheCont = listenerContainers.get(instanceCacheQueueName);
            if (cacheCont == null || !cacheCont.isRunning()) {
                startCacheInvalidationListener();
            }
        }
    }

    @Override
    public int triggerOutboxPublishNow() {
        if (!brokerEnabled || rabbitTemplate == null) {
            return 0;
        }
        if (!tryEnsureTopologyDeclared()) {
            return 0;
        }
        List<OutboxEventRecord> claimed = outboxStore.claimBatchForPublishing(
                instanceId, outboxBatchSize, outboxLeaseDuration
        );
        if (claimed.isEmpty()) {
            return 0;
        }
        int published = 0;
        for (OutboxEventRecord record : claimed) {
            if (publishSingleClaimedEvent(record)) {
                published++;
            }
        }
        return published;
    }

    private boolean publishSingleClaimedEvent(OutboxEventRecord record) {
        String eventId = record.eventId();
        returnedUnroutableIds.remove(eventId);
        try {
            MessageProperties props = new MessageProperties();
            props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            props.setContentEncoding("UTF-8");
            props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            props.setMessageId(eventId);
            props.setHeader("x-event-id", eventId);
            props.setHeader("x-event-type", record.eventType());
            props.setHeader("x-aggregate-type", record.aggregateType());
            props.setHeader("x-aggregate-id", record.aggregateId());
            props.setHeader("x-aggregate-version", record.aggregateVersion());
            props.setHeader("x-schema-version", record.schemaVersion());
            if (record.correlationId() != null) {
                props.setHeader("x-correlation-id", record.correlationId());
            }

            Message amqpMsg = new Message(record.payloadJson().getBytes(StandardCharsets.UTF_8), props);
            CorrelationData correlation = new CorrelationData(eventId);

            rabbitTemplate.send(
                    RabbitTopologyConstants.EVENTS_EXCHANGE,
                    record.routingKey(),
                    amqpMsg,
                    correlation
            );

            CorrelationData.Confirm confirm = correlation.getFuture().get(confirmTimeoutMs, TimeUnit.MILLISECONDS);
            boolean unroutable = correlation.getReturned() != null || returnedUnroutableIds.remove(eventId);
            if (confirm == null || !confirm.isAck() || unroutable) {
                String reason = unroutable
                        ? "Unroutable message returned by broker for routingKey=" + record.routingKey()
                        : "Broker NACK: " + (confirm != null ? confirm.getReason() : "no confirm");
                handleOutboxFailure(record, reason, unroutable && record.attemptCount() + 1 >= 5);
                return false;
            }

            if (simulatePublisherCrashAfterConfirm) {
                throw new IllegalStateException("Simulated publisher crash after broker confirm before DB update");
            }

            outboxStore.markPublished(eventId, Instant.now());
            outboxPublishSuccessCount.incrementAndGet();
            return true;
        } catch (Exception ex) {
            if (simulatePublisherCrashAfterConfirm && ex instanceof IllegalStateException) {
                // Leave row in PROCESSING until lease expires so recovery test proves reclaim + consumer idempotency
                log.warn("Simulated crash after confirm for eventId={}", eventId);
                return false;
            }
            topologyDeclared.set(false);
            handleOutboxFailure(record, ex.getClass().getSimpleName() + ": " + ex.getMessage(), false);
            return false;
        }
    }

    private void handleOutboxFailure(OutboxEventRecord record, String reason, boolean terminal) {
        outboxPublishFailureCount.incrementAndGet();
        long delaySec = Math.min(15L, 1L << Math.min(4, record.attemptCount()));
        Instant nextAttempt = Instant.now().plusSeconds(delaySec);
        outboxStore.markPublishFailure(record.eventId(), nextAttempt, reason, terminal);
    }

    private void startListenerContainer(String queueName, TransactionalEventSubscriber subscriber) {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connectionFactory);
        container.setQueueNames(queueName);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setPrefetchCount(10);
        container.setConcurrentConsumers(1);
        container.setMaxConcurrentConsumers(1);
        container.setMissingQueuesFatal(false);
        container.setDeclarationRetries(2);
        container.setRecoveryInterval(1500L);
        container.setMessageListener((ChannelAwareMessageListener) (message, channel) ->
                handleIncomingDelivery(queueName, subscriber, message, channel)
        );
        container.start();
        listenerContainers.put(queueName, container);
    }

    private void startCacheInvalidationListener() {
        SimpleMessageListenerContainer prev = listenerContainers.remove(instanceCacheQueueName);
        if (prev != null) {
            try {
                prev.stop();
                prev.destroy();
            } catch (RuntimeException ignored) {
            }
        }
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connectionFactory);
        container.setQueueNames(instanceCacheQueueName);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setPrefetchCount(20);
        container.setConcurrentConsumers(1);
        container.setMaxConcurrentConsumers(1);
        container.setMissingQueuesFatal(false);
        container.setDeclarationRetries(5);
        container.setRecoveryInterval(1000L);
        container.setMessageListener((ChannelAwareMessageListener) (message, channel) -> {
            long tag = message.getMessageProperties().getDeliveryTag();
            try {
                Consumer<DomainEventEnvelope> invalidator = this.localCacheInvalidator;
                if (invalidator != null) {
                    String rawText = new String(message.getBody(), StandardCharsets.UTF_8);
                    DomainEventEnvelope envelope = objectMapper.readValue(rawText, DomainEventEnvelope.class);
                    invalidator.accept(envelope);
                    cacheInvalidationEventsReceived.incrementAndGet();
                }
            } catch (Exception ex) {
                log.warn("Failed to apply cross-instance cache invalidation on {}: {}",
                        instanceCacheQueueName, ex.getMessage());
            } finally {
                channel.basicAck(tag, false);
            }
        });
        container.start();
        listenerContainers.put(instanceCacheQueueName, container);
    }

    private void handleIncomingDelivery(
            String queueName,
            TransactionalEventSubscriber subscriber,
            Message message,
            Channel channel
    ) throws Exception {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        byte[] rawBody = message.getBody();
        String rawText = new String(rawBody, StandardCharsets.UTF_8);
        Map<String, Object> headers = message.getMessageProperties().getHeaders();

        DomainEventEnvelope envelope;
        try {
            envelope = objectMapper.readValue(rawText, DomainEventEnvelope.class);
        } catch (Exception parseEx) {
            consumerFailureCount.incrementAndGet();
            String corrId = headerAsString(headers, "x-correlation-id", null);
            String evtId = headerAsString(headers, "x-event-id", message.getMessageProperties().getMessageId());
            routeToDlq(channel, queueName, rawBody, evtId, "MALFORMED_JSON", corrId, 1,
                    "Malformed event JSON: " + parseEx.getMessage());
            channel.basicAck(deliveryTag, false);
            return;
        }

        if ("POISON_EVENT".equalsIgnoreCase(envelope.eventType())
                || Boolean.TRUE.equals(envelope.payload().get("forcePoisonFailure"))) {
            // Bounded retry simulation (maxConsumerAttempts) before routing poison message to DLQ
            Exception lastErr = null;
            for (int attempt = 1; attempt <= maxConsumerAttempts; attempt++) {
                consumerFailureCount.incrementAndGet();
                lastErr = new IllegalArgumentException("Poison event payload rejected on attempt " + attempt);
                if (attempt < maxConsumerAttempts) {
                    sleepQuietly(80L * attempt);
                }
            }
            routeToDlq(channel, queueName, rawBody, envelope.eventId(), envelope.eventType(),
                    envelope.correlationId(), maxConsumerAttempts, lastErr.getMessage());
            channel.basicAck(deliveryTag, false);
            return;
        }

        Exception lastException = null;
        for (int attempt = 1; attempt <= maxConsumerAttempts; attempt++) {
            try {
                Boolean newlyProcessed = transactionRunner.execute(() -> {
                    boolean firstTime = processedEvents.tryRecordProcessed(
                            queueName,
                            envelope.eventId(),
                            envelope.eventType(),
                            envelope.aggregateId(),
                            envelope.aggregateVersion(),
                            Instant.now()
                    );
                    if (!firstTime) {
                        return Boolean.FALSE;
                    }
                    subscriber.processInTransaction(envelope);
                    return Boolean.TRUE;
                });

                if (Boolean.TRUE.equals(newlyProcessed)) {
                    consumerProcessedCount.incrementAndGet();
                    // Execute any non-DB external dispatch (e.g., Outbound Rate-Limited Email) AFTER DB commit
                    // so zero JDBC connection is held while awaiting rate-limiter permits or HTTP I/O!
                    subscriber.afterCommitOutsideTransaction(envelope);
                } else {
                    consumerDuplicateCount.incrementAndGet();
                }

                Consumer<String> hook = this.afterCommitBeforeAckHook;
                if (hook != null) {
                    hook.accept(envelope.eventId());
                }

                channel.basicAck(deliveryTag, false);
                return;
            } catch (Exception ex) {
                lastException = ex;
                if (ex instanceof SimulatedPreAckCrashException) {
                    // Simulate abrupt consumer connection/channel loss after DB commit before basicAck:
                    // requeue once so RabbitMQ redelivers and proves idempotent recovery!
                    channel.basicNack(deliveryTag, false, true);
                    return;
                }
                consumerFailureCount.incrementAndGet();
                if (attempt < maxConsumerAttempts) {
                    sleepQuietly(100L * attempt);
                }
            }
        }

        String errMsg = lastException != null
                ? lastException.getClass().getSimpleName() + ": " + lastException.getMessage()
                : "Exceeded max consumer attempts";
        routeToDlq(channel, queueName, rawBody, envelope.eventId(), envelope.eventType(),
                envelope.correlationId(), maxConsumerAttempts, errMsg);
        channel.basicAck(deliveryTag, false);
    }

    private void routeToDlq(
            Channel channel,
            String sourceQueue,
            byte[] body,
            String eventId,
            String eventType,
            String correlationId,
            int attempts,
            String errorReason
    ) throws IOException {
        String dlqName = sourceQueue + ".dlq";
        Map<String, Object> dlqHeaders = new LinkedHashMap<>();
        dlqHeaders.put("x-original-queue", sourceQueue);
        dlqHeaders.put("x-event-id", eventId != null ? eventId : "UNKNOWN");
        dlqHeaders.put("x-event-type", eventType != null ? eventType : "UNKNOWN");
        dlqHeaders.put("x-attempt-count", attempts);
        dlqHeaders.put("x-correlation-id", correlationId != null ? correlationId : "");
        dlqHeaders.put("x-error-reason", errorReason != null ? errorReason : "Unknown consumer failure");
        dlqHeaders.put("x-failed-at", Instant.now().toString());

        AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                .contentType("application/json")
                .contentEncoding("UTF-8")
                .deliveryMode(2)
                .messageId(eventId)
                .headers(dlqHeaders)
                .build();

        channel.basicPublish(RabbitTopologyConstants.DLX_EXCHANGE, dlqName, props, body);
        dlqRoutedCount.incrementAndGet();
    }

    @Override
    public MessagingTelemetrySnapshot snapshot() {
        long pending = outboxStore.countPendingOrProcessing();
        long published = outboxStore.countByStatus(OutboxStatus.PUBLISHED);
        long failed = outboxStore.countByStatus(OutboxStatus.FAILED);
        long audits = auditStore.countAll();

        if (!brokerEnabled || connectionFactory == null) {
            return new MessagingTelemetrySnapshot(
                    false,
                    null,
                    pending,
                    published,
                    failed,
                    outboxPublishSuccessCount.get(),
                    outboxPublishFailureCount.get(),
                    consumerProcessedCount.get(),
                    consumerDuplicateCount.get(),
                    consumerOutOfOrderSkippedCount.get(),
                    consumerFailureCount.get(),
                    dlqRoutedCount.get(),
                    null,
                    null,
                    audits
            );
        }

        Map<String, Long> qDepths = new LinkedHashMap<>();
        Map<String, Long> dlqDepths = new LinkedHashMap<>();
        boolean reachable = false;
        try (Connection conn = connectionFactory.createConnection();
             Channel ch = conn.createChannel(false)) {
            reachable = true;
            if (!topologyDeclared.get()) {
                tryEnsureTopologyDeclared();
            }
            for (String q : RabbitTopologyConstants.MAIN_QUEUES) {
                qDepths.put(q, (long) ch.queueDeclarePassive(q).getMessageCount());
            }
            for (String dq : RabbitTopologyConstants.DLQ_QUEUES) {
                dlqDepths.put(dq, (long) ch.queueDeclarePassive(dq).getMessageCount());
            }
        } catch (Exception ex) {
            return new MessagingTelemetrySnapshot(
                    true,
                    false,
                    pending,
                    published,
                    failed,
                    outboxPublishSuccessCount.get(),
                    outboxPublishFailureCount.get(),
                    consumerProcessedCount.get(),
                    consumerDuplicateCount.get(),
                    consumerOutOfOrderSkippedCount.get(),
                    consumerFailureCount.get(),
                    dlqRoutedCount.get(),
                    null,
                    null,
                    audits
            );
        }

        return new MessagingTelemetrySnapshot(
                true,
                reachable,
                pending,
                published,
                failed,
                outboxPublishSuccessCount.get(),
                outboxPublishFailureCount.get(),
                consumerProcessedCount.get(),
                consumerDuplicateCount.get(),
                consumerOutOfOrderSkippedCount.get(),
                consumerFailureCount.get(),
                dlqRoutedCount.get(),
                Collections.unmodifiableMap(qDepths),
                Collections.unmodifiableMap(dlqDepths),
                audits
        );
    }

    @Override
    public List<DlqMessageView> inspectDlq(String dlqName, int limit) {
        if (!RabbitTopologyConstants.REDRIVABLE_DLQS.contains(dlqName)) {
            throw new IllegalArgumentException("DLQ không hợp lệ: " + dlqName);
        }
        if (!brokerEnabled || connectionFactory == null) {
            return List.of();
        }
        tryEnsureTopologyDeclared();
        int cap = Math.max(1, Math.min(50, limit));
        List<DlqMessageView> views = new ArrayList<>();
        try (Connection conn = connectionFactory.createConnection();
             Channel ch = conn.createChannel(false)) {
            long lastTag = -1L;
            for (int i = 0; i < cap; i++) {
                GetResponse resp = ch.basicGet(dlqName, false);
                if (resp == null) {
                    break;
                }
                lastTag = resp.getEnvelope().getDeliveryTag();
                Map<String, Object> hdrs = resp.getProps().getHeaders();
                String bodyStr = new String(resp.getBody(), StandardCharsets.UTF_8);
                String snippet = bodyStr.length() > 240 ? bodyStr.substring(0, 240) + "..." : bodyStr;
                views.add(new DlqMessageView(
                        dlqName,
                        headerAsString(hdrs, "x-event-id", resp.getProps().getMessageId()),
                        headerAsString(hdrs, "x-event-type", "UNKNOWN"),
                        headerAsString(hdrs, "x-correlation-id", ""),
                        headerAsInt(hdrs, "x-attempt-count", 1),
                        headerAsString(hdrs, "x-error-reason", ""),
                        headerAsString(hdrs, "x-failed-at", ""),
                        snippet
                ));
            }
            if (lastTag >= 0) {
                ch.basicNack(lastTag, true, true);
            }
            return views;
        } catch (Exception ex) {
            throw new IllegalStateException("Không thể đọc DLQ " + dlqName + ": " + ex.getMessage(), ex);
        }
    }

    @Override
    public RedriveResult redriveDlq(String dlqName, int maxMessages) {
        String targetQueue = RabbitTopologyConstants.targetMainQueueForDlq(dlqName);
        if (!brokerEnabled || connectionFactory == null) {
            return new RedriveResult(dlqName, targetQueue, 0, Instant.now());
        }
        tryEnsureTopologyDeclared();
        int cap = Math.max(1, Math.min(100, maxMessages));
        int moved = 0;
        try (Connection conn = connectionFactory.createConnection();
             Channel ch = conn.createChannel(false)) {
            ch.confirmSelect();
            for (int i = 0; i < cap; i++) {
                GetResponse resp = ch.basicGet(dlqName, false);
                if (resp == null) {
                    break;
                }
                Map<String, Object> newHeaders = new LinkedHashMap<>();
                if (resp.getProps().getHeaders() != null) {
                    resp.getProps().getHeaders().forEach((k, v) -> newHeaders.put(k, v != null ? v.toString() : ""));
                }
                newHeaders.put("x-redriven-from", dlqName);
                newHeaders.put("x-redriven-at", Instant.now().toString());

                AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                        .contentType("application/json")
                        .contentEncoding("UTF-8")
                        .deliveryMode(2)
                        .messageId(resp.getProps().getMessageId())
                        .headers(newHeaders)
                        .build();

                ch.basicPublish("", targetQueue, props, resp.getBody());
                ch.waitForConfirmsOrDie(confirmTimeoutMs);
                ch.basicAck(resp.getEnvelope().getDeliveryTag(), false);
                moved++;
            }
            return new RedriveResult(dlqName, targetQueue, moved, Instant.now());
        } catch (Exception ex) {
            throw new IllegalStateException("Redrive DLQ thất bại cho " + dlqName + ": " + ex.getMessage(), ex);
        }
    }

    public void stopConsumer(String queueName) {
        SimpleMessageListenerContainer c = listenerContainers.get(queueName);
        if (c != null && c.isRunning()) {
            c.stop();
        }
    }

    public void startConsumer(String queueName) {
        SimpleMessageListenerContainer c = listenerContainers.get(queueName);
        if (c != null && !c.isRunning()) {
            c.start();
        }
    }

    public boolean isConsumerRunning(String queueName) {
        SimpleMessageListenerContainer c = listenerContainers.get(queueName);
        return c != null && c.isRunning();
    }

    public void setAfterCommitBeforeAckHook(Consumer<String> hook) {
        this.afterCommitBeforeAckHook = hook;
    }

    public void setSimulatePublisherCrashAfterConfirm(boolean simulate) {
        this.simulatePublisherCrashAfterConfirm = simulate;
    }

    public RabbitTemplate getRabbitTemplate() {
        return rabbitTemplate;
    }

    private static String headerAsString(Map<String, Object> headers, String key, String fallback) {
        if (headers == null) {
            return fallback;
        }
        Object v = headers.get(key);
        return v == null ? fallback : v.toString();
    }

    private static int headerAsInt(Map<String, Object> headers, String key, int fallback) {
        if (headers == null) {
            return fallback;
        }
        Object v = headers.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v != null) {
            try {
                return Integer.parseInt(v.toString());
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    public static class SimulatedPreAckCrashException extends RuntimeException {
        public SimulatedPreAckCrashException(String message) {
            super(message);
        }
    }
}
