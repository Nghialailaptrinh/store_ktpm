package vn.edu.sales.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.JobWorkQueuePort;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.BackgroundJobStatus;
import vn.edu.sales.domain.model.OutboxEventRecord;
import vn.edu.sales.domain.model.OutboxStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcOutboxEventStore;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Regression suite for F02 (Durable Transactional Outbox Job Dispatch, Offline Broker Acceptance,
 * Outbox Backlog Admission Control, Competing Outbox Dispatchers, and Pre-Dispatch Cancellation).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:durable-job-outbox-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.messaging.enabled=true",
        "app.messaging.host=127.0.0.1",
        "app.messaging.port=65529",
        "app.messaging.consumers-enabled=false",
        "app.messaging.outbox-polling-enabled=false",
        "app.messaging.cache-invalidation-enabled=false",
        "app.jobs.worker-enabled=false",
        "app.jobs.recovery-enabled=false",
        "app.jobs.max-active-jobs=50",
        "app.jobs.max-outbox-backlog=4"
})
@AutoConfigureMockMvc
class DurableJobDispatchOutboxIT {

    @Autowired vn.edu.sales.application.service.BackgroundJobService jobs;

    @Test
    void dueRetrySurvivesLossOfOriginalDeliveryAndIsDispatchedOnlyOnce() throws Exception {
        var result = mvc.perform(post("/api/admin/report-jobs")
                        .header("Authorization", adminToken).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reportType\":\"REVENUE\",\"priority\":\"LOW\"}"))
                .andExpect(status().isAccepted()).andReturn();
        String id = json.readTree(result.getResponse().getContentAsString()).get("jobId").asText();
        var original = outboxStore.claimBatchForPublishing("publisher", 1, Duration.ofSeconds(30)).get(0);
        assertThat(outboxStore.markPublished(original, Instant.now())).isTrue();
        var claim = jobStore.tryClaimForExecution(id, "worker", Instant.now(), Duration.ofSeconds(30));
        assertThat(jobStore.releaseForRetry(id, claim.claimToken(), "temporary failure",
                Instant.now().plusSeconds(60))).isTrue();
        assertThat(jobs.recoverExpiredRunningJobs(10)).isZero();
        // Simulate elapsed backoff after the original broker message has already been acknowledged.
        jdbc.update("UPDATE background_jobs SET next_attempt_at = created_at WHERE job_id = ?", id);
        assertThat(jobs.recoverExpiredRunningJobs(10)).isOne();
        assertThat(jobs.recoverExpiredRunningJobs(10)).isZero();
        var pending = outboxStore.claimBatchForPublishing("recovery", 10, Duration.ofSeconds(30));
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).routingKey()).isEqualTo(original.routingKey());
        assertThat(pending.get(0).aggregateId()).isEqualTo(id);
        assertThat(jobStore.findById(id).orElseThrow().attemptCount()).isOne();
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired TokenProvider tokens;
    @Autowired BackgroundJobStore jobStore;
    @Autowired JdbcOutboxEventStore outboxStore;
    @Autowired MessagingOperationsPort messagingOps;

    private User admin;
    private String adminToken;

    @BeforeEach
    void setUp() {
        for (String table : List.of(
                "import_job_committed_skus", "import_job_row_errors", "background_jobs",
                "activity_audit_logs", "notifications", "consumer_aggregate_versions", "processed_events", "outbox_events",
                "product_images", "user_avatars", "upload_sessions",
                "shipment_requests", "payments", "shipments",
                "order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users"
        )) {
            jdbc.update("DELETE FROM " + table);
        }
        admin = users.save(new User(
                null, "admin-f02-" + UUID.randomUUID() + "@example.test",
                "hash", "Admin F02", Role.ADMIN, UserStatus.ACTIVE, null
        ));
        adminToken = "Bearer " + tokens.generate(admin.email(), Role.ADMIN);
    }

    @Test
    void offlineRabbitMqStillPersistsImportAndReportJobsWithDurableOutboxDispatchIntentAndNeverSilentlyExecutesLocally() throws Exception {
        String csv = "sku,name,description,price,stockQuantity,status\nF02-SKU-1,Item F02,Desc,120000,5,ACTIVE\n";
        String importReq = json.writeValueAsString(java.util.Map.of("csvContent", csv, "priority", "NORMAL"));

        // 1. Submit Import Job while RabbitMQ is completely unreachable (port 65529 offline) -> HTTP 202 QUEUED!
        MvcResult impRes = mvc.perform(post("/api/admin/import-jobs")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(importReq))
                .andExpect(status().isAccepted())
                .andReturn();
        JsonNode impJson = json.readTree(impRes.getResponse().getContentAsString());
        String importJobId = impJson.get("jobId").asText();
        assertThat(impJson.get("status").asText()).isEqualTo("QUEUED");

        // 2. Submit Report Job while RabbitMQ is offline -> HTTP 202 QUEUED!
        MvcResult repRes = mvc.perform(post("/api/admin/report-jobs")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reportType\":\"REVENUE\",\"priority\":\"LOW\"}"))
                .andExpect(status().isAccepted())
                .andReturn();
        String reportJobId = json.readTree(repRes.getResponse().getContentAsString()).get("jobId").asText();

        // Both jobs remain strictly QUEUED (no silent local execution fallback when broker is required!)
        BackgroundJob persistedImport = jobStore.findById(importJobId).orElseThrow();
        BackgroundJob persistedReport = jobStore.findById(reportJobId).orElseThrow();
        assertThat(persistedImport.status()).isEqualTo(BackgroundJobStatus.QUEUED);
        assertThat(persistedReport.status()).isEqualTo(BackgroundJobStatus.QUEUED);

        // Both jobs have atomic durable JobDispatchRequested rows in outbox_events!
        List<OutboxEventRecord> claimed = outboxStore.claimBatchForPublishing("verify-publisher", 10, Duration.ofSeconds(30));
        assertThat(claimed).hasSize(2);
        assertThat(claimed).extracting(OutboxEventRecord::aggregateType)
                .containsOnly(DomainEventOutboxPort.AVG_BACKGROUND_JOB_AGGREGATE_TYPE);
        assertThat(claimed).extracting(OutboxEventRecord::eventType)
                .containsOnly(DomainEventOutboxPort.JOB_DISPATCH_EVENT_TYPE);
        assertThat(claimed).extracting(OutboxEventRecord::routingKey)
                .containsExactlyInAnyOrder("store.jobs.normal", "store.jobs.low");

        OutboxEventRecord importOutbox = claimed.stream()
                .filter(r -> r.aggregateId().equals(importJobId))
                .findFirst().orElseThrow();
        JobWorkQueuePort.JobClaimCheckMessage parsedClaim =
                json.readValue(importOutbox.payloadJson(), JobWorkQueuePort.JobClaimCheckMessage.class);
        assertThat(parsedClaim.jobId()).isEqualTo(importJobId);
        assertThat(parsedClaim.objectKey()).startsWith("imports/admin-" + admin.id() + "/");
        assertThat(parsedClaim.checksum()).isNotBlank();
    }

    @Test
    void twoCompetingOutboxDispatchersClaimDisjointlyAndFenceStalePublisherAfterLeaseExpiry() throws Exception {
        mvc.perform(post("/api/admin/report-jobs")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reportType\":\"ORDERS\",\"priority\":\"NORMAL\"}"))
                .andExpect(status().isAccepted());

        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<OutboxEventRecord>> dispA = pool.submit(() -> {
                assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
                return outboxStore.claimBatchForPublishing("dispatcher-A", 10, Duration.ofMillis(60));
            });
            Future<List<OutboxEventRecord>> dispB = pool.submit(() -> {
                assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
                return outboxStore.claimBatchForPublishing("dispatcher-B", 10, Duration.ofMillis(60));
            });
            gate.countDown();

            List<OutboxEventRecord> batchA = dispA.get(5, TimeUnit.SECONDS);
            List<OutboxEventRecord> batchB = dispB.get(5, TimeUnit.SECONDS);
            List<OutboxEventRecord> combined = new ArrayList<>();
            combined.addAll(batchA);
            combined.addAll(batchB);
            assertThat(combined).hasSize(1);

            OutboxEventRecord firstClaim = combined.get(0);

            // Simulate publisher crash / stall past 60ms lease -> recovery dispatcher reclaims
            Thread.sleep(90L);
            List<OutboxEventRecord> reclaimed = outboxStore.claimBatchForPublishing(
                    "dispatcher-recovery", 10, Duration.ofSeconds(30)
            );
            assertThat(reclaimed).hasSize(1);
            OutboxEventRecord secondClaim = reclaimed.get(0);
            assertThat(secondClaim.claimedBy()).isNotEqualTo(firstClaim.claimedBy());

            // Stale firstClaim token CANNOT mark outbox row PUBLISHED!
            assertThat(outboxStore.markPublished(firstClaim, Instant.now())).isFalse();
            // Active secondClaim token succeeds!
            assertThat(outboxStore.markPublished(secondClaim, Instant.now())).isTrue();
            assertThat(outboxStore.countByStatus(OutboxStatus.PUBLISHED)).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void enforcesOutboxBacklogBackpressureWhileKeepingStatusListingAndCancellationResponsive() throws Exception {
        // Fill outbox backlog up to max-outbox-backlog=4 while broker is offline
        List<String> jobIds = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            MvcResult r = mvc.perform(post("/api/admin/report-jobs")
                            .header("Authorization", adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reportType\":\"REVENUE\",\"priority\":\"LOW\"}"))
                    .andExpect(status().isAccepted())
                    .andReturn();
            jobIds.add(json.readTree(r.getResponse().getContentAsString()).get("jobId").asText());
        }

        // 5th LOW report job is cleanly throttled with 429 + Retry-After because outbox backlog == 4!
        mvc.perform(post("/api/admin/report-jobs")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reportType\":\"REVENUE\",\"priority\":\"LOW\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));

        // HIGH priority urgent job still gets emergency 25% headroom (ceil(4 * 1.25) = 5)
        mvc.perform(post("/api/admin/priority-jobs")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobType\":\"SEND_NOTIFICATION\",\"priority\":\"HIGH\",\"parameter\":\"Emergency\"}"))
                .andExpect(status().isAccepted());

        // Control operations (listing, status inspection, cancelling a QUEUED job before dispatch) remain responsive!
        mvc.perform(get("/api/admin/jobs?page=0&size=10").header("Authorization", adminToken))
                .andExpect(status().isOk());
        mvc.perform(get("/api/admin/jobs/" + jobIds.get(0)).header("Authorization", adminToken))
                .andExpect(status().isOk());
        mvc.perform(post("/api/admin/jobs/" + jobIds.get(0) + "/cancel").header("Authorization", adminToken))
                .andExpect(status().isOk());
        assertThat(jobStore.findById(jobIds.get(0)).orElseThrow().status()).isEqualTo(BackgroundJobStatus.CANCELLED);
        assertThat(messagingOps.triggerOutboxPublishNow()).isZero();
    }
}
