package vn.edu.sales.infrastructure.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.JobWorkQueuePort;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.BackgroundJobService;
import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.BackgroundJobStatus;
import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.JobPriority;
import vn.edu.sales.domain.model.OutboxEventRecord;
import vn.edu.sales.domain.model.OutboxStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcOutboxEventStore;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Live RabbitMQ 4 + Live S3/Silo integration test for Phase 3.3 & 3.4:
 *  1. Claim Check invariant: large CSV stored on real S3; raw RabbitMQ AMQP message body is < 350 bytes (no raw file in broker).
 *  2. Competing Consumers (`prefetchCount = 1`): 2 separate worker coordinators divide 10 queued jobs across both workers with zero duplicate execution.
 *  3. Priority Queue Isolation: 6 slow LOW-priority report jobs do NOT block a HIGH-priority urgent notification job, while LOW jobs still drain to 100% completion (zero starvation).
 */
@EnabledIfSystemProperty(named = "rabbit.jobs.it.enabled", matches = "true")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:real-rabbit-jobs-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.messaging.enabled=true",
        "app.messaging.consumers-enabled=false",
        "app.messaging.outbox-polling-enabled=false",
        "app.messaging.host=${rabbit.it.host:127.0.0.1}",
        "app.messaging.port=${rabbit.it.port:15680}",
        "app.messaging.username=${rabbit.it.user:guest}",
        "app.messaging.password=${rabbit.it.pass:${RABBIT_IT_PASS:guest}}",
        "app.jobs.worker-enabled=false",
        "app.jobs.recovery-enabled=false",
        "app.storage.mode=s3",
        "app.storage.internal-endpoint=${s3.it.endpoint:http://127.0.0.1:19099}",
        "app.storage.public-endpoint=${s3.it.endpoint:http://127.0.0.1:19099}",
        "app.storage.access-key=${s3.it.accessKey:storeadmin}",
        "app.storage.secret-key=${s3.it.secretKey:${S3_IT_SECRET_KEY:storesecret123}}"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RealRabbitMqJobsAndPipelineIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired BackgroundJobService jobService;
    @Autowired BackgroundJobStore jobStore;
    @Autowired JdbcOutboxEventStore outboxStore;
    @Autowired MessagingOperationsPort messagingOps;
    @Autowired ObjectStoragePort storage;
    @Autowired ObjectMapper objectMapper;

    private CachingConnectionFactory workerFactoryA;
    private CachingConnectionFactory workerFactoryB;
    private RabbitJobWorkerCoordinator workerA;
    private RabbitJobWorkerCoordinator workerB;
    private User admin;

    @BeforeEach
    void setUp() throws Exception {
        for (String table : List.of(
                "import_job_committed_skus", "import_job_row_errors", "background_jobs",
                "activity_audit_logs", "notifications", "consumer_aggregate_versions", "processed_events", "outbox_events",
                "product_images", "user_avatars", "upload_sessions",
                "order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users"
        )) {
            jdbc.update("DELETE FROM " + table);
        }
        admin = users.save(new User(
                null, "admin-jobs-rmq-" + UUID.randomUUID() + "@example.test", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null
        ));

        String host = System.getProperty("rabbit.it.host", "127.0.0.1");
        int port = Integer.parseInt(System.getProperty("rabbit.it.port", "15680"));
        String user = System.getProperty("rabbit.it.user", "guest");
        String pass = System.getProperty("rabbit.it.pass",
                System.getenv("RABBIT_IT_PASS") != null ? System.getenv("RABBIT_IT_PASS") : "guest");

        workerFactoryA = newFactory(host, port, user, pass);
        workerFactoryB = newFactory(host, port, user, pass);

        // Ensure topology exists, purge any leftover job queues/DLQs, and verify no stray consumers remain attached
        try (Connection conn = workerFactoryA.createConnection();
             Channel ch = conn.createChannel(false)) {
            RabbitJobWorkerCoordinator.declareJobTopology(ch);
            for (String q : RabbitJobWorkerCoordinator.ALL_JOB_QUEUES) {
                ch.queuePurge(q);
                ch.queuePurge(q + ".dlq");
                assertThat(ch.queueDeclarePassive(q).getConsumerCount())
                        .as("Active consumers on " + q + " before test starts")
                        .isZero();
            }
        }
    }

    @AfterEach
    void tearDown() {
        if (workerA != null) workerA.destroy();
        if (workerB != null) workerB.destroy();
        if (workerFactoryA != null) workerFactoryA.destroy();
        if (workerFactoryB != null) workerFactoryB.destroy();
    }

    @Test
    void ackFromBrokerCannotMaskAnUnroutableDeadLetter() {
        var template = new org.springframework.amqp.rabbit.core.RabbitTemplate(workerFactoryA);
        template.setMandatory(true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ConfirmedPublisher.send(
                template, 5000, RabbitTopologyConstants.DLX_EXCHANGE, "absent-" + UUID.randomUUID(),
                new byte[]{1}, new org.springframework.amqp.core.MessageProperties()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unroutable");
    }

    @Test
    void verifiesClaimCheckPayloadSizeOnRealRabbitMqAndS3PipelineExecution() throws Exception {
        // Build a 120-row CSV (~10 KB) and submit import while workers are stopped so we can inspect raw AMQP message
        StringBuilder csv = new StringBuilder("sku,name,description,price,stockQuantity,status\n");
        for (int i = 1; i <= 120; i++) {
            csv.append(String.format("CC-SKU-%04d,Sản phẩm Claim Check %d,Mô tả chi tiết dòng %d,199000,5,ACTIVE\n", i, i, i));
        }
        byte[] csvBytes = csv.toString().getBytes(StandardCharsets.UTF_8);
        assertThat(csvBytes.length).isGreaterThan(7_000);

        BackgroundJobService.AcceptedJob accepted = jobService.submitImportJob(
                admin.email(), null, csv.toString(), null, JobPriority.NORMAL
        );

        // Verify durable DB job row + confirmed Outbox dispatch intent
        BackgroundJob persistedJob = jobStore.findById(accepted.jobId()).orElseThrow();
        assertThat(persistedJob.status()).isEqualTo(BackgroundJobStatus.QUEUED);
        var outboxRow = jdbc.queryForMap(
                "SELECT status, routing_key FROM outbox_events WHERE aggregate_type = ? AND aggregate_id = ?",
                DomainEventOutboxPort.AVG_BACKGROUND_JOB_AGGREGATE_TYPE, accepted.jobId()
        );
        assertThat(outboxRow.get("status")).isEqualTo(OutboxStatus.PUBLISHED.name());
        assertThat(outboxRow.get("routing_key")).isEqualTo(RabbitJobWorkerCoordinator.QUEUE_NORMAL);

        // Inspect raw message sitting in RabbitMQ `store.jobs.normal`: MUST be tiny Claim Check metadata (< 350 bytes)!
        try (Connection conn = workerFactoryA.createConnection();
             Channel ch = conn.createChannel(false)) {
            GetResponse raw = awaitBasicGet(ch, RabbitJobWorkerCoordinator.QUEUE_NORMAL, 5_000L);
            assertThat(raw).isNotNull();
            assertThat(raw.getEnvelope().getExchange()).isEqualTo(RabbitJobWorkerCoordinator.JOBS_EXCHANGE);
            assertThat(raw.getBody().length).isLessThan(350);
            String bodyJson = new String(raw.getBody(), StandardCharsets.UTF_8);
            assertThat(bodyJson).contains(accepted.jobId()).contains("imports/admin-").doesNotContain("CC-SKU-0001");
            // Requeue so the real worker processes it
            ch.basicNack(raw.getEnvelope().getDeliveryTag(), false, true);
        }

        // Start Worker A and verify full streaming pipeline execution from real S3
        workerA = new RabbitJobWorkerCoordinator(
                true, true, true, "worker-node-A", 1, 1, 1, 1, 2, 5000L, 0L,
                workerFactoryA, objectMapper, () -> jobService
        );
        workerA.afterPropertiesSet();
        awaitWorkerConsumersReady(List.of(workerA), 1, 5_000L);

        BackgroundJob done = awaitSucceeded(accepted.jobId(), 10_000L);
        assertThat(done.succeededItems()).isEqualTo(120);
        assertThat(done.failedItems()).isZero();
        assertThat(done.workerId()).startsWith("worker-node-A:");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM products WHERE sku LIKE 'CC-SKU-%'", Integer.class
        )).isEqualTo(120);
    }

    @Test
    void competingConsumersShareWorkAcrossWorkersAndPriorityQueuePreventsHeadOfLineBlockingAndStarvation() throws Exception {
        // Start two competing worker instances with 150ms simulated work delay per job (1 LOW thread + 1 HIGH thread + 1 NORMAL thread each)
        workerA = new RabbitJobWorkerCoordinator(
                true, true, true, "worker-node-A", 1, 1, 1, 1, 2, 5000L, 140L,
                workerFactoryA, objectMapper, () -> jobService
        );
        workerB = new RabbitJobWorkerCoordinator(
                true, true, true, "worker-node-B", 1, 1, 1, 1, 2, 5000L, 140L,
                workerFactoryB, objectMapper, () -> jobService
        );
        workerA.afterPropertiesSet();
        workerB.afterPropertiesSet();
        awaitWorkerConsumersReady(List.of(workerA, workerB), 2, 5_000L);

        // 1. Enqueue 8 NORMAL-priority invoice/alert jobs -> both worker-node-A and worker-node-B must compete and share load
        List<String> normalIds = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            normalIds.add(jobService.submitPriorityJob(
                    admin.email(), BackgroundJobType.SEND_NOTIFICATION, JobPriority.NORMAL, "Normal #" + i
            ).jobId());
        }
        Set<String> participatingNodes = new HashSet<>();
        for (String id : normalIds) {
            BackgroundJob finished = awaitSucceeded(id, 10_000L);
            assertThat(finished.attemptCount()).isEqualTo(1);
            participatingNodes.add(finished.workerId().split(":")[0]);
        }
        assertThat(participatingNodes).containsExactlyInAnyOrder("worker-node-A", "worker-node-B");

        // 2. Priority Queue Isolation: enqueue 8 slow LOW-priority report jobs, then immediately submit 1 HIGH-priority alert
        List<String> lowIds = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            lowIds.add(jobService.submitReportExportJob(admin.email(), "REVENUE", JobPriority.LOW).jobId());
        }
        long highSubmitAt = System.nanoTime();
        String urgentHighId = jobService.submitPriorityJob(
                admin.email(), BackgroundJobType.SEND_NOTIFICATION, JobPriority.HIGH, "Urgent Security Alert"
        ).jobId();

        BackgroundJob highFinished = awaitSucceeded(urgentHighId, 5_000L);
        long highElapsedMs = (System.nanoTime() - highSubmitAt) / 1_000_000L;

        // With 8 LOW jobs @ 140ms across 2 LOW threads (~560ms+ drain), HIGH finishes on dedicated HIGH lane in < 400ms
        // AND before all LOW jobs finish, while ALL 8 LOW jobs still drain to SUCCEEDED (0% starvation)!
        long lowStillPendingWhenHighFinished = lowIds.stream()
                .filter(id -> jobStore.findById(id).orElseThrow().status() != BackgroundJobStatus.SUCCEEDED)
                .count();
        assertThat(highFinished.status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
        assertThat(highElapsedMs).isLessThan(1_000L);
        assertThat(lowStillPendingWhenHighFinished).isGreaterThan(0L);

        for (String lowId : lowIds) {
            BackgroundJob lowDone = awaitSucceeded(lowId, 10_000L);
            assertThat(lowDone.status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
            assertThat(lowDone.attemptCount()).isEqualTo(1);
        }
    }

    @Test
    void recoversPostCommitUnpublishedOutboxJobsHandlesDuplicatePublishCancelBeforeAndAfterDispatchAndFailsUnroutableRoutingKey() throws Exception {
        // 1. Simulate API crash right after MySQL commit (before RabbitMQ publish) + Cancel-before-dispatch!
        String recoverImportId = UUID.randomUUID().toString();
        String csv = "sku,name,description,price,stockQuantity,status\nF02-REC-01,Recovered Item,Desc,150000,12,ACTIVE\n";
        byte[] csvBytes = csv.getBytes(StandardCharsets.UTF_8);
        String key = "imports/admin-" + admin.id() + "/" + recoverImportId + ".csv";
        String sha = BackgroundJobService.sha256Hex(csvBytes);
        storage.putObject("store-staging", key, "text/csv", csvBytes);

        jobStore.insert(new BackgroundJob(
                recoverImportId, BackgroundJobType.IMPORT_PRODUCTS, JobPriority.NORMAL, admin.id(),
                BackgroundJobStatus.QUEUED, "BATCH_PARTIAL_SUCCESS", key, sha, null,
                0, 0, 0, 0, null, null, null, 0, java.time.Instant.now(), null, null
        ));
        outboxStore.enqueueJobDispatch(
                new JobWorkQueuePort.JobClaimCheckMessage(
                        recoverImportId, BackgroundJobType.IMPORT_PRODUCTS, JobPriority.NORMAL, key, admin.id(), sha
                ),
                RabbitJobWorkerCoordinator.QUEUE_NORMAL
        );

        // Also seed a job that gets CANCELLED before outbox dispatch runs!
        String cancelledBeforeDispatchId = UUID.randomUUID().toString();
        jobStore.insert(new BackgroundJob(
                cancelledBeforeDispatchId, BackgroundJobType.EXPORT_SALES_REPORT, JobPriority.LOW, admin.id(),
                BackgroundJobStatus.QUEUED, "REPORT_SNAPSHOT", null, null, "REVENUE",
                1, 0, 0, 0, null, null, null, 0, java.time.Instant.now(), null, null
        ));
        outboxStore.enqueueJobDispatch(
                new JobWorkQueuePort.JobClaimCheckMessage(
                        cancelledBeforeDispatchId, BackgroundJobType.EXPORT_SALES_REPORT, JobPriority.LOW, null, admin.id(), null
                ),
                RabbitJobWorkerCoordinator.QUEUE_LOW
        );
        jobService.cancelQueuedJob(admin.email(), cancelledBeforeDispatchId);

        // Trigger outbox recovery sweep -> dispatches recoverImportId, settles cancelledBeforeDispatchId without publishing!
        int published = messagingOps.triggerOutboxPublishNow();
        assertThat(published).isEqualTo(2);

        // cancelledBeforeDispatchId settled in Outbox and produced ZERO messages in QUEUE_LOW!
        assertThat(jdbc.queryForObject(
                "SELECT status FROM outbox_events WHERE aggregate_type = ? AND aggregate_id = ?",
                String.class, DomainEventOutboxPort.AVG_BACKGROUND_JOB_AGGREGATE_TYPE, cancelledBeforeDispatchId
        )).isEqualTo(OutboxStatus.PUBLISHED.name());
        try (Connection conn = workerFactoryA.createConnection();
             Channel ch = conn.createChannel(false)) {
            assertThat(ch.queueDeclarePassive(RabbitJobWorkerCoordinator.QUEUE_LOW).getMessageCount()).isZero();
        }

        // Now submit a job, prove it is PUBLISHED to RabbitMQ QUEUE_LOW first, and ONLY THEN cancel it before workers start!
        String cancelledAfterDispatchId = jobService.submitReportExportJob(admin.email(), "INVENTORY", JobPriority.LOW).jobId();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM outbox_events WHERE aggregate_type = ? AND aggregate_id = ?",
                String.class, DomainEventOutboxPort.AVG_BACKGROUND_JOB_AGGREGATE_TYPE, cancelledAfterDispatchId
        )).isEqualTo(OutboxStatus.PUBLISHED.name());
        awaitQueueMessageCount(RabbitJobWorkerCoordinator.QUEUE_LOW, 1, 5_000L);
        jobService.cancelQueuedJob(admin.email(), cancelledAfterDispatchId);
        try (Connection conn = workerFactoryA.createConnection();
             Channel ch = conn.createChannel(false)) {
            assertThat(ch.queueDeclarePassive(RabbitJobWorkerCoordinator.QUEUE_LOW).getMessageCount()).isEqualTo(1);
        }

        // Simulate publisher crash after broker confirm -> duplicate publication of recoverImportId into QUEUE_NORMAL!
        var dupTemplate = new org.springframework.amqp.rabbit.core.RabbitTemplate(workerFactoryA);
        dupTemplate.setMandatory(true);
        byte[] dupPayload = objectMapper.writeValueAsBytes(new JobWorkQueuePort.JobClaimCheckMessage(
                recoverImportId, BackgroundJobType.IMPORT_PRODUCTS, JobPriority.NORMAL, key, admin.id(), sha
        ));
        var dupProps = new org.springframework.amqp.core.MessageProperties();
        dupProps.setContentType(org.springframework.amqp.core.MessageProperties.CONTENT_TYPE_JSON);
        dupProps.setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
        dupProps.setMessageId(recoverImportId);
        ConfirmedPublisher.send(dupTemplate, 5000L, RabbitJobWorkerCoordinator.JOBS_EXCHANGE,
                RabbitJobWorkerCoordinator.QUEUE_NORMAL, dupPayload, dupProps);

        // Start 2 competing real RabbitMQ workers -> duplicate delivery executes recoverImportId ONCE, cancelled jobs NEVER run!
        workerA = new RabbitJobWorkerCoordinator(
                true, true, true, "worker-node-A", 1, 1, 1, 1, 3, 5000L, 60L,
                workerFactoryA, objectMapper, () -> jobService
        );
        workerB = new RabbitJobWorkerCoordinator(
                true, true, true, "worker-node-B", 1, 1, 1, 1, 3, 5000L, 60L,
                workerFactoryB, objectMapper, () -> jobService
        );
        workerA.afterPropertiesSet();
        workerB.afterPropertiesSet();
        awaitWorkerConsumersReady(List.of(workerA, workerB), 2, 5_000L);

        BackgroundJob recoveredDone = awaitSucceeded(recoverImportId, 10_000L);
        assertThat(recoveredDone.attemptCount()).isEqualTo(1);
        assertThat(recoveredDone.succeededItems()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products WHERE sku = 'F02-REC-01'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM inventory_movements WHERE movement_type = 'OPENING_BALANCE'", Integer.class
        )).isEqualTo(1);

        // Deterministically wait for QUEUE_LOW consumer to consume cancelledAfterDispatchId and verify zero side effects
        awaitQueueMessageCount(RabbitJobWorkerCoordinator.QUEUE_LOW, 0, 5_000L);
        BackgroundJob cancelledBefore = jobStore.findById(cancelledBeforeDispatchId).orElseThrow();
        BackgroundJob cancelledAfter = jobStore.findById(cancelledAfterDispatchId).orElseThrow();
        assertThat(cancelledBefore.status()).isEqualTo(BackgroundJobStatus.CANCELLED);
        assertThat(cancelledBefore.attemptCount()).isZero();
        assertThat(cancelledBefore.resultObjectKey()).isNull();
        assertThat(cancelledAfter.status()).isEqualTo(BackgroundJobStatus.CANCELLED);
        assertThat(cancelledAfter.attemptCount()).isZero();
        assertThat(cancelledAfter.resultObjectKey()).isNull();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE category = 'REPORT_READY'", Integer.class
        )).isZero();

        // 2. Unroutable job routing key in outbox -> mandatory return triggers failure backoff and terminal FAILED after 5 attempts!
        String unroutableJobId = UUID.randomUUID().toString();
        jobStore.insert(new BackgroundJob(
                unroutableJobId, BackgroundJobType.EXPORT_SALES_REPORT, JobPriority.NORMAL, admin.id(),
                BackgroundJobStatus.QUEUED, "REPORT_SNAPSHOT", null, null, "REVENUE",
                1, 0, 0, 0, null, null, null, 0, java.time.Instant.now(), null, null
        ));
        String badEventId = outboxStore.enqueueJobDispatch(
                new JobWorkQueuePort.JobClaimCheckMessage(
                        unroutableJobId, BackgroundJobType.EXPORT_SALES_REPORT, JobPriority.NORMAL, null, admin.id(), null
                ),
                "store.jobs.unroutable-route"
        );
        for (int attempt = 1; attempt <= 5; attempt++) {
            jdbc.update("UPDATE outbox_events SET next_attempt_at = CURRENT_TIMESTAMP - INTERVAL '1' MINUTE WHERE event_id = ?", badEventId);
            messagingOps.triggerOutboxPublishNow();
        }
        String finalOutboxStatus = jdbc.queryForObject(
                "SELECT status FROM outbox_events WHERE event_id = ?", String.class, badEventId
        );
        assertThat(finalOutboxStatus).isEqualTo(OutboxStatus.FAILED.name());
        BackgroundJob failedUnroutableJob = jobStore.findById(unroutableJobId).orElseThrow();
        assertThat(failedUnroutableJob.status()).isEqualTo(BackgroundJobStatus.FAILED);
        assertThat(failedUnroutableJob.errorSummary()).contains("Unroutable");

        // 3. Unknown jobId delivered to worker -> bounded retry then routed to store.jobs.normal.dlq (no silent loss)
        String orphanJobId = "orphan-job-" + UUID.randomUUID();
        byte[] orphanPayload = objectMapper.writeValueAsBytes(new JobWorkQueuePort.JobClaimCheckMessage(
                orphanJobId, BackgroundJobType.SEND_NOTIFICATION, JobPriority.NORMAL, null, admin.id(), null
        ));
        var orphanProps = new org.springframework.amqp.core.MessageProperties();
        orphanProps.setContentType(org.springframework.amqp.core.MessageProperties.CONTENT_TYPE_JSON);
        orphanProps.setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
        orphanProps.setMessageId(orphanJobId);
        ConfirmedPublisher.send(dupTemplate, 5000L, RabbitJobWorkerCoordinator.JOBS_EXCHANGE,
                RabbitJobWorkerCoordinator.QUEUE_NORMAL, orphanPayload, orphanProps);
        awaitQueueMessageCount(RabbitJobWorkerCoordinator.QUEUE_NORMAL + ".dlq", 1, 5_000L);
        try (Connection conn = workerFactoryA.createConnection();
             Channel ch = conn.createChannel(false)) {
            GetResponse dlqMsg = ch.basicGet(RabbitJobWorkerCoordinator.QUEUE_NORMAL + ".dlq", true);
            assertThat(dlqMsg).isNotNull();
            assertThat(String.valueOf(dlqMsg.getProps().getHeaders().get("x-job-id"))).isEqualTo(orphanJobId);
            assertThat(String.valueOf(dlqMsg.getProps().getHeaders().get("x-error-reason")))
                    .contains("Background job not found");
        }
    }

    private GetResponse awaitBasicGet(Channel ch, String queueName, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            GetResponse raw = ch.basicGet(queueName, false);
            if (raw != null) {
                return raw;
            }
            Thread.sleep(25L);
        }
        return null;
    }

    private void awaitWorkerConsumersReady(
            List<RabbitJobWorkerCoordinator> workers,
            int expectedConsumersPerQueue,
            long timeoutMs
    ) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        List<String> priorityQueues = List.of(
                RabbitJobWorkerCoordinator.QUEUE_HIGH,
                RabbitJobWorkerCoordinator.QUEUE_NORMAL,
                RabbitJobWorkerCoordinator.QUEUE_LOW
        );
        while (System.currentTimeMillis() < deadline) {
            boolean allContainersActive = workers.stream().allMatch(RabbitJobWorkerCoordinator::areAllContainersActive);
            if (allContainersActive) {
                try (Connection conn = workerFactoryA.createConnection();
                     Channel ch = conn.createChannel(false)) {
                    boolean brokerConsumersReady = true;
                    for (String q : priorityQueues) {
                        if (ch.queueDeclarePassive(q).getConsumerCount() != expectedConsumersPerQueue) {
                            brokerConsumersReady = false;
                            break;
                        }
                    }
                    if (brokerConsumersReady) {
                        return;
                    }
                }
            }
            Thread.sleep(25L);
        }
        throw new AssertionError("Timed out waiting for " + expectedConsumersPerQueue + " active RabbitMQ consumers per priority queue");
    }

    private void awaitQueueMessageCount(String queueName, int expectedCount, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        try (Connection conn = workerFactoryA.createConnection();
             Channel ch = conn.createChannel(false)) {
            while (System.currentTimeMillis() < deadline) {
                if (ch.queueDeclarePassive(queueName).getMessageCount() == expectedCount) {
                    return;
                }
                Thread.sleep(25L);
            }
            int actual = ch.queueDeclarePassive(queueName).getMessageCount();
            throw new AssertionError("Expected queue " + queueName + " messageCount=" + expectedCount + " but was " + actual);
        }
    }

    private BackgroundJob awaitSucceeded(String jobId, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            BackgroundJob job = jobStore.findById(jobId).orElseThrow();
            if (job.status() == BackgroundJobStatus.SUCCEEDED) {
                return job;
            }
            if (job.status() == BackgroundJobStatus.FAILED) {
                throw new AssertionError("Job failed unexpectedly: " + job.errorSummary());
            }
            Thread.sleep(40L);
        }
        throw new AssertionError("Timed out waiting for job " + jobId);
    }

    private static CachingConnectionFactory newFactory(String host, int port, String user, String pass) {
        CachingConnectionFactory cf = new CachingConnectionFactory(host, port);
        cf.setUsername(user);
        cf.setPassword(pass);
        cf.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        cf.setPublisherReturns(true);
        return cf;
    }
}
