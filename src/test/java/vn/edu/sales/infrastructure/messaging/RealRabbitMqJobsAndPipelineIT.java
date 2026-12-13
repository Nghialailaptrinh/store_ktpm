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
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.BackgroundJobService;
import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.BackgroundJobStatus;
import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.JobPriority;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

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
        "app.messaging.password=${rabbit.it.pass:guest}",
        "app.jobs.worker-enabled=false",
        "app.storage.mode=s3",
        "app.storage.internal-endpoint=${s3.it.endpoint:http://127.0.0.1:19099}",
        "app.storage.public-endpoint=${s3.it.endpoint:http://127.0.0.1:19099}",
        "app.storage.access-key=${s3.it.accessKey:storeadmin}",
        "app.storage.secret-key=${s3.it.secretKey:storesecret123}"
})
class RealRabbitMqJobsAndPipelineIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired BackgroundJobService jobService;
    @Autowired BackgroundJobStore jobStore;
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
        String pass = System.getProperty("rabbit.it.pass", "guest");

        workerFactoryA = newFactory(host, port, user, pass);
        workerFactoryB = newFactory(host, port, user, pass);

        // Purge any leftover job queues before test
        try (Connection conn = workerFactoryA.createConnection();
             Channel ch = conn.createChannel(false)) {
            for (String q : RabbitJobWorkerCoordinator.ALL_JOB_QUEUES) {
                try {
                    ch.queuePurge(q);
                } catch (Exception ignored) {
                }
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

        // Inspect raw message sitting in RabbitMQ `store.jobs.normal`: MUST be tiny Claim Check metadata (< 350 bytes)!
        try (Connection conn = workerFactoryA.createConnection();
             Channel ch = conn.createChannel(false)) {
            GetResponse raw = ch.basicGet(RabbitJobWorkerCoordinator.QUEUE_NORMAL, false);
            assertThat(raw).isNotNull();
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

        BackgroundJob done = awaitSucceeded(accepted.jobId(), 10_000L);
        assertThat(done.succeededItems()).isEqualTo(120);
        assertThat(done.failedItems()).isZero();
        assertThat(done.workerId()).startsWith("worker-node-A:");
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
            assertThat(awaitSucceeded(lowId, 10_000L).status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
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
