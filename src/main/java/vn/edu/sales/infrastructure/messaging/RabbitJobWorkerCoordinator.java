package vn.edu.sales.infrastructure.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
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
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import vn.edu.sales.application.port.out.JobWorkQueuePort;
import vn.edu.sales.application.service.BackgroundJobService;
import vn.edu.sales.domain.model.JobPriority;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * RabbitMQ Queue-Based Load Leveling, Priority Queue Isolation (`store.jobs.high`, `store.jobs.normal`,
 * `store.jobs.low`), and Competing Consumers coordinator (`prefetchCount = 1`) (Phase 3.3 & 3.4).
 */
public class RabbitJobWorkerCoordinator implements JobWorkQueuePort, InitializingBean, DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(RabbitJobWorkerCoordinator.class);

    public static final String JOBS_EXCHANGE = "store.jobs.exchange";
    public static final String QUEUE_HIGH = "store.jobs.high";
    public static final String QUEUE_NORMAL = "store.jobs.normal";
    public static final String QUEUE_LOW = "store.jobs.low";
    public static final String QUEUE_FIFO = "store.jobs.fifo";

    public static final List<String> ALL_JOB_QUEUES = List.of(QUEUE_HIGH, QUEUE_NORMAL, QUEUE_LOW, QUEUE_FIFO);

    private final boolean brokerEnabled;
    private final boolean workerConsumersEnabled;
    private final boolean priorityIsolationEnabled;
    private final String workerId;
    private final int highConcurrency;
    private final int normalConcurrency;
    private final int lowConcurrency;
    private final int fifoConcurrency;
    private final int maxJobAttempts;
    private final long confirmTimeoutMs;
    private final long simulatedJobWorkDelayMs;

    private final CachingConnectionFactory connectionFactory;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final Supplier<BackgroundJobService> jobServiceSupplier;

    private final ExecutorService localFallbackExecutor;
    private final Runnable immediateOutboxDispatchTrigger;
    private final Map<String, SimpleMessageListenerContainer> containers = new ConcurrentHashMap<>();
    private final AtomicBoolean topologyDeclared = new AtomicBoolean(false);
    private final AtomicLong jobsCompletedCount = new AtomicLong();
    private final AtomicLong jobsFailedCount = new AtomicLong();
    private volatile boolean ownsConnectionFactory = false;

    public RabbitJobWorkerCoordinator(
            boolean brokerEnabled,
            boolean workerConsumersEnabled,
            boolean priorityIsolationEnabled,
            String workerId,
            int highConcurrency,
            int normalConcurrency,
            int lowConcurrency,
            int fifoConcurrency,
            int maxJobAttempts,
            long confirmTimeoutMs,
            long simulatedJobWorkDelayMs,
            CachingConnectionFactory connectionFactory,
            ObjectMapper objectMapper,
            Supplier<BackgroundJobService> jobServiceSupplier
    ) {
        this(
                brokerEnabled,
                workerConsumersEnabled,
                priorityIsolationEnabled,
                workerId,
                highConcurrency,
                normalConcurrency,
                lowConcurrency,
                fifoConcurrency,
                maxJobAttempts,
                confirmTimeoutMs,
                simulatedJobWorkDelayMs,
                connectionFactory,
                objectMapper,
                jobServiceSupplier,
                null
        );
    }

    public RabbitJobWorkerCoordinator(
            boolean brokerEnabled,
            boolean workerConsumersEnabled,
            boolean priorityIsolationEnabled,
            String workerId,
            int highConcurrency,
            int normalConcurrency,
            int lowConcurrency,
            int fifoConcurrency,
            int maxJobAttempts,
            long confirmTimeoutMs,
            long simulatedJobWorkDelayMs,
            CachingConnectionFactory connectionFactory,
            ObjectMapper objectMapper,
            Supplier<BackgroundJobService> jobServiceSupplier,
            Runnable immediateOutboxDispatchTrigger
    ) {
        this.brokerEnabled = brokerEnabled;
        this.workerConsumersEnabled = workerConsumersEnabled;
        this.priorityIsolationEnabled = priorityIsolationEnabled;
        this.workerId = (workerId == null || workerId.isBlank())
                ? "worker-" + UUID.randomUUID().toString().substring(0, 8)
                : workerId;
        this.highConcurrency = Math.max(1, highConcurrency);
        this.normalConcurrency = Math.max(1, normalConcurrency);
        this.lowConcurrency = Math.max(1, lowConcurrency);
        this.fifoConcurrency = Math.max(1, fifoConcurrency);
        this.maxJobAttempts = Math.max(1, maxJobAttempts);
        this.confirmTimeoutMs = Math.max(500L, confirmTimeoutMs);
        this.simulatedJobWorkDelayMs = Math.max(0L, simulatedJobWorkDelayMs);
        this.connectionFactory = connectionFactory;
        this.objectMapper = objectMapper;
        this.jobServiceSupplier = jobServiceSupplier;
        this.immediateOutboxDispatchTrigger = immediateOutboxDispatchTrigger;

        if (brokerEnabled) {
            if (connectionFactory == null) {
                throw new IllegalStateException("app.messaging.enabled=true nhưng thiếu RabbitMQ ConnectionFactory");
            }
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
            this.rabbitTemplate = tpl;
            this.localFallbackExecutor = null;
        } else {
            this.rabbitTemplate = null;
            this.localFallbackExecutor = workerConsumersEnabled
                    ? Executors.newFixedThreadPool(2)
                    : null;
        }
    }

    public void setOwnsConnectionFactory(boolean ownsConnectionFactory) {
        this.ownsConnectionFactory = ownsConnectionFactory;
    }

    public boolean areAllContainersActive() {
        if (!workerConsumersEnabled) {
            return false;
        }
        if (containers.isEmpty()) {
            return false;
        }
        for (SimpleMessageListenerContainer c : containers.values()) {
            if (!c.isRunning() || c.getActiveConsumerCount() <= 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void afterPropertiesSet() {
        if (!brokerEnabled || connectionFactory == null) {
            return;
        }
        tryEnsureJobTopologyDeclared();
        if (workerConsumersEnabled) {
            if (priorityIsolationEnabled) {
                startWorkerContainer(QUEUE_HIGH, highConcurrency);
                startWorkerContainer(QUEUE_NORMAL, normalConcurrency);
                startWorkerContainer(QUEUE_LOW, lowConcurrency);
            } else {
                startWorkerContainer(QUEUE_FIFO, fifoConcurrency);
            }
        }
    }

    @Override
    public void destroy() {
        for (SimpleMessageListenerContainer c : containers.values()) {
            try {
                c.stop();
                c.destroy();
            } catch (RuntimeException ignored) {
            }
        }
        containers.clear();
        topologyDeclared.set(false);
        if (localFallbackExecutor != null) {
            localFallbackExecutor.shutdownNow();
        }
        if (ownsConnectionFactory && connectionFactory != null) {
            try {
                connectionFactory.destroy();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public static void declareJobTopology(Channel ch) throws java.io.IOException {
        ch.exchangeDeclare(JOBS_EXCHANGE, "direct", true, false, null);
        ch.exchangeDeclare(RabbitTopologyConstants.DLX_EXCHANGE, "direct", true, false, null);
        for (String q : ALL_JOB_QUEUES) {
            String dlq = q + ".dlq";
            ch.queueDeclare(dlq, true, false, false, null);
            ch.queueBind(dlq, RabbitTopologyConstants.DLX_EXCHANGE, dlq);
            Map<String, Object> args = Map.of(
                    "x-dead-letter-exchange", RabbitTopologyConstants.DLX_EXCHANGE,
                    "x-dead-letter-routing-key", dlq
            );
            ch.queueDeclare(q, true, false, false, args);
            ch.queueBind(q, JOBS_EXCHANGE, q);
        }
    }

    public boolean tryEnsureJobTopologyDeclared() {
        if (!brokerEnabled || connectionFactory == null) {
            return false;
        }
        if (topologyDeclared.get()) {
            return true;
        }
        try (Connection conn = connectionFactory.createConnection();
             Channel ch = conn.createChannel(false)) {
            declareJobTopology(ch);
            topologyDeclared.set(true);
            return true;
        } catch (Exception ex) {
            log.warn("Job queue topology declaration deferred: {}", ex.getMessage());
            return false;
        }
    }

    @Override
    public boolean isBrokerEnabled() {
        return brokerEnabled;
    }

    @Override
    public String resolveTargetQueue(JobPriority priority) {
        return resolveRoutingQueue(priority);
    }

    @Override
    public void tryTriggerImmediateDispatch() {
        if (!brokerEnabled || immediateOutboxDispatchTrigger == null) {
            return;
        }
        try {
            immediateOutboxDispatchTrigger.run();
        } catch (RuntimeException ex) {
            log.debug("Immediate job outbox dispatch deferred to scheduled sweep: {}", ex.getMessage());
        }
    }

    @Override
    public void enqueueClaimCheck(JobClaimCheckMessage claim) {
        if (!brokerEnabled) {
            if (localFallbackExecutor != null) {
                localFallbackExecutor.submit(() -> {
                    try {
                        BackgroundJobService.ExecutionOutcome out =
                                jobServiceSupplier.get().executeClaimedJob(claim, workerId, false);
                        if (out == BackgroundJobService.ExecutionOutcome.COMPLETED) {
                            jobsCompletedCount.incrementAndGet();
                        }
                    } catch (RuntimeException ex) {
                        jobsFailedCount.incrementAndGet();
                        log.warn("Local background job {} failed: {}", claim.jobId(), ex.getMessage());
                    }
                });
            }
            return;
        }
        if (rabbitTemplate == null) {
            throw new IllegalStateException("RabbitMQ job broker chưa được khởi tạo");
        }

        if (!tryEnsureJobTopologyDeclared()) {
            throw new IllegalStateException("RabbitMQ job broker hiện không khả dụng");
        }

        String targetQueue = resolveRoutingQueue(claim.priority());
        try {
            byte[] payload = objectMapper.writeValueAsBytes(claim);
            MessageProperties props = new MessageProperties();
            props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            props.setContentEncoding("UTF-8");
            props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            props.setMessageId(claim.jobId());
            props.setHeader("x-job-id", claim.jobId());
            props.setHeader("x-job-type", claim.jobType().name());
            props.setHeader("x-job-priority", claim.priority().name());
            props.setHeader("x-enqueued-at-ms", System.currentTimeMillis());

            ConfirmedPublisher.send(rabbitTemplate, confirmTimeoutMs, JOBS_EXCHANGE, targetQueue, payload, props);
        } catch (Exception ex) {
            topologyDeclared.set(false);
            throw new IllegalStateException("Không thể đưa job vào hàng đợi RabbitMQ: " + ex.getMessage(), ex);
        }
    }

    private String resolveRoutingQueue(JobPriority priority) {
        if (!priorityIsolationEnabled) {
            return QUEUE_FIFO;
        }
        return switch (priority != null ? priority : JobPriority.NORMAL) {
            case HIGH -> QUEUE_HIGH;
            case NORMAL -> QUEUE_NORMAL;
            case LOW -> QUEUE_LOW;
        };
    }

    private void startWorkerContainer(String queueName, int concurrency) {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connectionFactory);
        container.setQueueNames(queueName);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        // prefetch=1 guarantees fair work distribution across Competing Consumers (Section VI.5 & VI.7)
        container.setPrefetchCount(1);
        container.setConcurrentConsumers(concurrency);
        container.setMaxConcurrentConsumers(concurrency);
        container.setMissingQueuesFatal(false);
        container.setRecoveryInterval(1500L);
        container.setMessageListener((ChannelAwareMessageListener) (message, channel) ->
                handleJobDelivery(queueName, message, channel)
        );
        container.start();
        containers.put(queueName, container);
    }

    private void handleJobDelivery(String queueName, Message message, Channel channel) throws Exception {
        long tag = message.getMessageProperties().getDeliveryTag();
        byte[] rawBody = message.getBody();
        JobClaimCheckMessage claim;
        try {
            claim = objectMapper.readValue(rawBody, JobClaimCheckMessage.class);
        } catch (Exception badJson) {
            jobsFailedCount.incrementAndGet();
            publishJobToDlq(queueName, rawBody, "MALFORMED", 1, badJson.getMessage());
            channel.basicAck(tag, false);
            return;
        }

        Exception lastErr = null;
        int executedAttempts = 0;
        for (int attempt = 1; attempt <= maxJobAttempts; attempt++) {
            executedAttempts = attempt;
            try {
                if (simulatedJobWorkDelayMs > 0) {
                    Thread.sleep(simulatedJobWorkDelayMs);
                }
                String threadWorkerId = workerId + ":" + Thread.currentThread().getName();
                BackgroundJobService svc = jobServiceSupplier.get();
                BackgroundJobService.ExecutionOutcome outcome = svc.executeClaimedJob(claim, threadWorkerId, false);
                switch (outcome) {
                    case COMPLETED -> {
                        jobsCompletedCount.incrementAndGet();
                        channel.basicAck(tag, false);
                        return;
                    }
                    case SKIPPED_ALREADY_TERMINAL, LOST_OWNERSHIP_FENCED, SKIPPED_ACTIVE_LEASE_HELD -> {
                        channel.basicAck(tag, false);
                        return;
                    }
                    case SKIPPED_NOT_FOUND -> {
                        lastErr = new IllegalStateException("Background job not found: " + claim.jobId());
                        if (attempt < maxJobAttempts) {
                            Thread.sleep(150L * attempt);
                            continue;
                        }
                    }
                    case SKIPPED_MAX_ATTEMPTS_EXHAUSTED -> {
                        jobsFailedCount.incrementAndGet();
                        publishJobToDlq(queueName, rawBody, claim.jobId(), attempt, "Max execution attempts exhausted");
                        channel.basicAck(tag, false);
                        return;
                    }
                    case SKIPPED_RETRY_NOT_DUE -> {
                        if (attempt < maxJobAttempts) {
                            Thread.sleep(150L * attempt);
                            continue;
                        }
                        channel.basicAck(tag, false);
                        return;
                    }
                }
            } catch (Exception ex) {
                lastErr = ex;
                if (jobServiceSupplier.get().isTerminalJob(claim.jobId())) {
                    break;
                }
                if (attempt < maxJobAttempts) {
                    Thread.sleep(150L * attempt);
                }
            }
        }

        jobsFailedCount.incrementAndGet();
        String reason = lastErr != null ? lastErr.getMessage() : "Job exceeded max attempts";
        publishJobToDlq(queueName, rawBody, claim.jobId(), Math.max(1, executedAttempts), reason);
        channel.basicAck(tag, false);
    }

    private void publishJobToDlq(
            String sourceQueue,
            byte[] body,
            String jobId,
            int attempts,
            String reason
    ) throws Exception {
        String dlq = sourceQueue + ".dlq";
        Map<String, Object> hdrs = new LinkedHashMap<>();
        hdrs.put("x-original-queue", sourceQueue);
        hdrs.put("x-job-id", jobId);
        hdrs.put("x-attempt-count", attempts);
        hdrs.put("x-error-reason", reason != null ? reason : "Job failed");
        hdrs.put("x-failed-at", Instant.now().toString());
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        props.setMessageId(jobId);
        hdrs.forEach(props::setHeader);
        ConfirmedPublisher.send(rabbitTemplate, confirmTimeoutMs, RabbitTopologyConstants.DLX_EXCHANGE, dlq, body, props);
    }

    @Override
    public QueueTelemetrySnapshot queueTelemetry() {
        int activeThreads = 0;
        if (workerConsumersEnabled) {
            activeThreads = priorityIsolationEnabled
                    ? (highConcurrency + normalConcurrency + lowConcurrency)
                    : fifoConcurrency;
        }
        if (!brokerEnabled || connectionFactory == null) {
            return new QueueTelemetrySnapshot(
                    false,
                    localFallbackExecutor != null ? 2 : 0,
                    null,
                    null,
                    jobsCompletedCount.get(),
                    jobsFailedCount.get()
            );
        }
        Map<String, Long> qDepths = new LinkedHashMap<>();
        Map<String, Long> dlqDepths = new LinkedHashMap<>();
        try (Connection conn = connectionFactory.createConnection();
             Channel ch = conn.createChannel(false)) {
            tryEnsureJobTopologyDeclared();
            for (String q : ALL_JOB_QUEUES) {
                qDepths.put(q, (long) ch.queueDeclarePassive(q).getMessageCount());
                dlqDepths.put(q + ".dlq", (long) ch.queueDeclarePassive(q + ".dlq").getMessageCount());
            }
            return new QueueTelemetrySnapshot(
                    true,
                    activeThreads,
                    Collections.unmodifiableMap(qDepths),
                    Collections.unmodifiableMap(dlqDepths),
                    jobsCompletedCount.get(),
                    jobsFailedCount.get()
            );
        } catch (Exception ex) {
            return new QueueTelemetrySnapshot(
                    true,
                    activeThreads,
                    null,
                    null,
                    jobsCompletedCount.get(),
                    jobsFailedCount.get()
            );
        }
    }
}
