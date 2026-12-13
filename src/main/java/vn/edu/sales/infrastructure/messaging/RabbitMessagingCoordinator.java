package vn.edu.sales.infrastructure.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.ShutdownSignalException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.scheduling.annotation.Scheduled;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.port.out.ProcessedEventStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.domain.model.BackgroundJob;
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
    private final BackgroundJobStore jobStore;
    private final ProcessedEventStore processedEvents;
    private final JdbcActivityAuditStore auditStore;
    private final TransactionRunner transactionRunner;
    private final ObjectMapper objectMapper;
    private final DeliveryAcknowledgement acknowledgement;

    private final Map<String, TransactionalEventSubscriber> subscribers;
    private final Map<String, SimpleMessageListenerContainer> listenerContainers = new ConcurrentHashMap<>();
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
    private volatile boolean ownsConnectionFactory = false;
    private volatile Consumer<DomainEventEnvelope> localCacheInvalidator;

    // Test hooks for deterministic fault injection (Mandatory Tests #10 & #12)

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
            DeliveryAcknowledgement acknowledgement,
            Map<String, TransactionalEventSubscriber> subscribers,
            AtomicLong consumerOutOfOrderSkippedCounter
    ) {
        this(
                brokerEnabled,
                consumersEnabled,
                outboxPollingEnabled,
                instanceId,
                outboxBatchSize,
                outboxLeaseDuration,
                maxConsumerAttempts,
                confirmTimeoutMs,
                connectionFactory,
                outboxStore,
                null,
                processedEvents,
                auditStore,
                transactionRunner,
                objectMapper,
                acknowledgement,
                subscribers,
                consumerOutOfOrderSkippedCounter
        );
    }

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
            BackgroundJobStore jobStore,
            ProcessedEventStore processedEvents,
            JdbcActivityAuditStore auditStore,
            TransactionRunner transactionRunner,
            ObjectMapper objectMapper,
            DeliveryAcknowledgement acknowledgement,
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
        this.jobStore = jobStore;
        this.processedEvents = processedEvents;
        this.auditStore = auditStore;
        this.transactionRunner = transactionRunner;
        this.objectMapper = objectMapper;
        this.acknowledgement = acknowledgement;
        this.subscribers = subscribers;
        this.consumerOutOfOrderSkippedCount = consumerOutOfOrderSkippedCounter;
        String safeInstanceToken = this.instanceId.replaceAll("[^A-Za-z0-9._-]", "-");
        this.instanceCacheQueueName = "store.cache.invalidate." + safeInstanceToken + "."
                + UUID.randomUUID().toString().substring(0, 6);

        if (brokerEnabled && connectionFactory != null) {
            connectionFactory.addConnectionListener(new ConnectionListener() {
                @Override
                public void onCreate(Connection connection) {
                }

                @Override
                public void onClose(Connection connection) {
                    topologyDeclared.set(false);
                }

                @Override
                public void onShutDown(ShutdownSignalException signal) {
                    topologyDeclared.set(false);
                }
            });
            RabbitTemplate tpl = new RabbitTemplate(connectionFactory);
            tpl.setMandatory(true);
            tpl.setReturnsCallback(returned -> {
                log.warn("Unroutable RabbitMQ message returned: replyText={} routingKey={}",
                        returned.getReplyText(), returned.getRoutingKey());
            });
            this.rabbitTemplate = tpl;
        } else {
            this.rabbitTemplate = null;
        }
    }

    public void setOwnsConnectionFactory(boolean ownsConnectionFactory) {
        this.ownsConnectionFactory = ownsConnectionFactory;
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
        topologyDeclared.set(false);
        if (ownsConnectionFactory && connectionFactory != null) {
            try {
                connectionFactory.destroy();
            } catch (RuntimeException ignored) {
            }
        }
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
                    List.of("order.*", "inventory.low-stock", "shipping.status-changed", "payment.confirmed", "email.requested"));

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

            RabbitJobWorkerCoordinator.declareJobTopology(ch);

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
        if (!brokerEnabled || (!outboxPollingEnabled && !consumersEnabled && !cacheInvalidationEnabled)) {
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

    private final java.util.Set<String> pausedQueues = new java.util.HashSet<>();

    private synchronized void ensureListenersRunning() {
        if (consumersEnabled) {
            for (Map.Entry<String, TransactionalEventSubscriber> entry : subscribers.entrySet()) {
                if (pausedQueues.contains(entry.getKey())) {
                    continue;
                }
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
        boolean isJobDispatch = DomainEventOutboxPort.AVG_BACKGROUND_JOB_AGGREGATE_TYPE.equals(record.aggregateType());
        if (isJobDispatch && jobStore != null) {
            BackgroundJob currentJob = jobStore.findById(record.aggregateId()).orElse(null);
            if (currentJob == null || currentJob.status().isTerminal()) {
                // Job was cancelled or already reached terminal state prior to broker dispatch: settle outbox intent cleanly
                return outboxStore.markPublished(record, Instant.now());
            }
        }

        String eventId = record.eventId();
        try {
            MessageProperties props = new MessageProperties();
            props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            props.setContentEncoding("UTF-8");
            props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            props.setMessageId(isJobDispatch ? record.aggregateId() : eventId);
            props.setHeader("x-event-id", eventId);
            props.setHeader("x-event-type", record.eventType());
            props.setHeader("x-aggregate-type", record.aggregateType());
            props.setHeader("x-aggregate-id", record.aggregateId());
            props.setHeader("x-aggregate-version", record.aggregateVersion());
            props.setHeader("x-schema-version", record.schemaVersion());
            if (isJobDispatch) {
                props.setHeader("x-job-id", record.aggregateId());
                props.setHeader("x-enqueued-at-ms", record.createdAt().toEpochMilli());
            }
            if (record.correlationId() != null) {
                props.setHeader("x-correlation-id", record.correlationId());
            }

            Message amqpMsg = new Message(record.payloadJson().getBytes(StandardCharsets.UTF_8), props);
            CorrelationData correlation = new CorrelationData();
            String targetExchange = isJobDispatch
                    ? RabbitJobWorkerCoordinator.JOBS_EXCHANGE
                    : RabbitTopologyConstants.EVENTS_EXCHANGE;

            rabbitTemplate.send(
                    targetExchange,
                    record.routingKey(),
                    amqpMsg,
                    correlation
            );

            CorrelationData.Confirm confirm = correlation.getFuture().get(confirmTimeoutMs, TimeUnit.MILLISECONDS);
            boolean unroutable = correlation.getReturned() != null;
            if (confirm == null || !confirm.isAck() || unroutable) {
                String reason = unroutable
                        ? "Unroutable message returned by broker for routingKey=" + record.routingKey()
                        : "Broker NACK: " + (confirm != null ? confirm.getReason() : "no confirm");
                boolean terminal = unroutable && record.attemptCount() + 1 >= 5;
                handleOutboxFailure(record, reason, terminal);
                if (terminal && isJobDispatch && jobStore != null) {
                    jobStore.failQueuedDispatchExhausted(record.aggregateId(), reason, Instant.now());
                }
                return false;
            }

            if (!outboxStore.markPublished(record, Instant.now())) return false;
            outboxPublishSuccessCount.incrementAndGet();
            return true;
        } catch (Exception ex) {
            topologyDeclared.set(false);
            handleOutboxFailure(record, ex.getClass().getSimpleName() + ": " + ex.getMessage(), false);
            return false;
        }
    }

    private void handleOutboxFailure(OutboxEventRecord record, String reason, boolean terminal) {
        outboxPublishFailureCount.incrementAndGet();
        long delaySec = Math.min(15L, 1L << Math.min(4, record.attemptCount()));
        Instant nextAttempt = Instant.now().plusSeconds(delaySec);
        outboxStore.markPublishFailure(record, nextAttempt, reason, terminal);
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
            routeToDlq(queueName, rawBody, evtId, "MALFORMED_JSON", corrId, 1,
                    "Malformed event JSON: " + parseEx.getMessage());
            acknowledgement.acknowledge(channel, deliveryTag);
            return;
        }

        Exception lastException = null;
        boolean postExternalMark = subscriber.requiresExternalCompletionBeforeProcessedMark(envelope);
        for (int attempt = 1; attempt <= maxConsumerAttempts; attempt++) {
            try {
                if (postExternalMark) {
                    if (processedEvents.isAlreadyProcessed(queueName, envelope.eventId())) {
                        consumerDuplicateCount.incrementAndGet();
                        lastException = null;
                        break;
                    }
                    subscriber.afterCommitOutsideTransaction(envelope);
                    Boolean recorded = transactionRunner.execute(() -> processedEvents.tryRecordProcessed(
                            queueName,
                            envelope.eventId(),
                            envelope.eventType(),
                            envelope.aggregateId(),
                            envelope.aggregateVersion(),
                            Instant.now()
                    ));
                    if (Boolean.TRUE.equals(recorded)) {
                        consumerProcessedCount.incrementAndGet();
                    } else {
                        consumerDuplicateCount.incrementAndGet();
                    }
                } else {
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
                        subscriber.afterCommitOutsideTransaction(envelope);
                    } else {
                        consumerDuplicateCount.incrementAndGet();
                    }
                }

                lastException = null;
                break;
            } catch (Exception ex) {
                lastException = ex;
                consumerFailureCount.incrementAndGet();
                if (attempt < maxConsumerAttempts) {
                    sleepQuietly(100L * attempt);
                }
            }
        }

        if (lastException == null) {
            acknowledgement.acknowledge(channel, deliveryTag);
            return;
        }
        String errMsg = lastException.getClass().getSimpleName() + ": " + lastException.getMessage();
        routeToDlq(queueName, rawBody, envelope.eventId(), envelope.eventType(),
                envelope.correlationId(), maxConsumerAttempts, errMsg);
        acknowledgement.acknowledge(channel, deliveryTag);
    }

    private void routeToDlq(
            String sourceQueue,
            byte[] body,
            String eventId,
            String eventType,
            String correlationId,
            int attempts,
            String errorReason
    ) throws Exception {
        String dlqName = sourceQueue + ".dlq";
        Map<String, Object> dlqHeaders = new LinkedHashMap<>();
        dlqHeaders.put("x-original-queue", sourceQueue);
        dlqHeaders.put("x-event-id", eventId != null ? eventId : "UNKNOWN");
        dlqHeaders.put("x-event-type", eventType != null ? eventType : "UNKNOWN");
        dlqHeaders.put("x-attempt-count", attempts);
        dlqHeaders.put("x-correlation-id", correlationId != null ? correlationId : "");
        dlqHeaders.put("x-error-reason", errorReason != null ? errorReason : "Unknown consumer failure");
        dlqHeaders.put("x-failed-at", Instant.now().toString());

        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setContentEncoding("UTF-8");
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        props.setMessageId(eventId);
        props.getHeaders().putAll(dlqHeaders);
        ConfirmedPublisher.send(rabbitTemplate, confirmTimeoutMs, RabbitTopologyConstants.DLX_EXCHANGE, dlqName, body, props);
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

                MessageProperties props = new MessageProperties();
                props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
                props.setContentEncoding("UTF-8");
                props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                props.setMessageId(resp.getProps().getMessageId());
                props.getHeaders().putAll(newHeaders);
                ConfirmedPublisher.send(rabbitTemplate, confirmTimeoutMs, "", targetQueue, resp.getBody(), props);
                ch.basicAck(resp.getEnvelope().getDeliveryTag(), false);
                moved++;
            }
            return new RedriveResult(dlqName, targetQueue, moved, Instant.now());
        } catch (Exception ex) {
            throw new IllegalStateException("Redrive DLQ thất bại cho " + dlqName + ": " + ex.getMessage(), ex);
        }
    }

    synchronized void stopConsumer(String queueName) {
        if (subscribers.containsKey(queueName)) {
            pausedQueues.add(queueName);
        }
        SimpleMessageListenerContainer c = listenerContainers.get(queueName);
        if (c != null && c.isRunning()) {
            c.stop();
        }
    }

    synchronized void startConsumer(String queueName) {
        pausedQueues.remove(queueName);
        SimpleMessageListenerContainer c = listenerContainers.get(queueName);
        if (c != null && !c.isRunning()) {
            c.start();
        }
    }

    public boolean isConsumerRunning(String queueName) {
        SimpleMessageListenerContainer c = listenerContainers.get(queueName);
        return c != null && c.isRunning();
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

}
