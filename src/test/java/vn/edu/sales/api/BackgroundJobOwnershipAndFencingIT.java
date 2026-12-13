package vn.edu.sales.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.JobWorkQueuePort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ReportDataReadPort;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.BackgroundJobService;
import vn.edu.sales.domain.exception.LostJobOwnershipException;
import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.BackgroundJobStatus;
import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.JobPriority;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.persistence.job.JdbcReportDataReadAdapter;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:bg-job-fencing-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.messaging.enabled=false",
        "app.jobs.worker-enabled=false",
        "app.jobs.recovery-enabled=false",
        "app.jobs.import-batch-size=2",
        "app.jobs.lease-seconds=30",
        "app.jobs.heartbeat-interval-ms=60000",
        "app.jobs.max-attempts=3",
        "app.jobs.retry-backoff-ms=50"
})
class BackgroundJobOwnershipAndFencingIT {

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-12-13T05:00:00Z"));

        void set(Instant instant) {
            current.set(instant);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @TestConfiguration
    static class BarrierReportConfig {
        @Bean
        @Primary
        MutableClock mutableJobClock() {
            return new MutableClock();
        }

        @Bean
        ControllableReportHook controllableReportHook() {
            return new ControllableReportHook();
        }

        @Bean
        @Primary
        ReportDataReadPort barrierReportDataReadPort(JdbcTemplate jdbc, ControllableReportHook hook) {
            JdbcReportDataReadAdapter delegate = new JdbcReportDataReadAdapter(jdbc, null);
            return new ReportDataReadPort() {
                @Override
                public String buildRevenueReportCsv() {
                    return hook.intercept(delegate::buildRevenueReportCsv);
                }

                @Override
                public String buildOrdersReportCsv(int maxRows) {
                    return hook.intercept(() -> delegate.buildOrdersReportCsv(maxRows));
                }

                @Override
                public String buildInventoryReportCsv() {
                    return hook.intercept(delegate::buildInventoryReportCsv);
                }

                @Override
                public String buildTopProductsReportCsv(int limit) {
                    return hook.intercept(() -> delegate.buildTopProductsReportCsv(limit));
                }

                @Override
                public String buildOrderInvoiceText(Long orderId) {
                    return hook.intercept(() -> delegate.buildOrderInvoiceText(orderId));
                }
            };
        }
    }

    static class ControllableReportHook {
        private volatile Runnable onEnter;

        void setOnEnter(Runnable onEnter) {
            this.onEnter = onEnter;
        }

        String intercept(Supplier<String> supplier) {
            Runnable hook = this.onEnter;
            if (hook != null) {
                hook.run();
            }
            return supplier.get();
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired BackgroundJobStore jobStore;
    @Autowired BackgroundJobService jobService;
    @Autowired ObjectStoragePort storage;
    @Autowired TransactionRunner transactions;
    @Autowired MutableClock mutableClock;
    @Autowired ControllableReportHook reportHook;

    private User admin;

    @BeforeEach
    void setUp() {
        reportHook.setOnEnter(null);
        mutableClock.set(Instant.parse("2026-12-13T05:00:00Z"));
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
                null, "admin-f01-" + UUID.randomUUID() + "@example.test",
                "hash", "Admin F01", Role.ADMIN, UserStatus.ACTIVE, null
        ));
    }

    @Test
    void overlappingWorkersCannotExecuteSameRunningJobWhenLeaseIsActive() throws Exception {
        String jobId = insertQueuedReportJob("REVENUE", 3);
        JobWorkQueuePort.JobClaimCheckMessage msg = reportClaim(jobId);

        AtomicInteger executionsEntered = new AtomicInteger();
        CountDownLatch workerAEnteredRunning = new CountDownLatch(1);
        CountDownLatch allowWorkerAToFinish = new CountDownLatch(1);

        reportHook.setOnEnter(() -> {
            int n = executionsEntered.incrementAndGet();
            if (n == 1) {
                workerAEnteredRunning.countDown();
                try {
                    assertThat(allowWorkerAToFinish.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<BackgroundJobService.ExecutionOutcome> futA =
                    pool.submit(() -> jobService.executeClaimedJob(msg, "worker-A", false));
            assertThat(workerAEnteredRunning.await(5, TimeUnit.SECONDS)).isTrue();

            BackgroundJob midFlight = jobStore.findById(jobId).orElseThrow();
            assertThat(midFlight.status()).isEqualTo(BackgroundJobStatus.RUNNING);
            assertThat(midFlight.claimToken()).startsWith("worker-A:");
            assertThat(midFlight.leaseExpiresAt()).isEqualTo(mutableClock.instant().plusSeconds(30));

            // Duplicate delivery arrives on Worker B while Worker A's lease is active!
            Future<BackgroundJobService.ExecutionOutcome> futB =
                    pool.submit(() -> jobService.executeClaimedJob(msg, "worker-B", false));
            assertThat(futB.get(5, TimeUnit.SECONDS))
                    .isEqualTo(BackgroundJobService.ExecutionOutcome.SKIPPED_ACTIVE_LEASE_HELD);

            allowWorkerAToFinish.countDown();
            assertThat(futA.get(5, TimeUnit.SECONDS))
                    .isEqualTo(BackgroundJobService.ExecutionOutcome.COMPLETED);
        } finally {
            pool.shutdownNow();
        }

        assertThat(executionsEntered.get()).isEqualTo(1);
        BackgroundJob completed = jobStore.findById(jobId).orElseThrow();
        assertThat(completed.status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
        assertThat(completed.workerId()).isEqualTo("worker-A");
        assertThat(completed.attemptCount()).isEqualTo(1);
        assertThat(completed.claimToken()).isNull();
        assertThat(completed.leaseExpiresAt()).isNull();
    }

    @Test
    void concurrentWorkersRacingToClaimQueuedJobGrantSingleValidOwner() throws Exception {
        String jobId = insertQueuedReportJob("REVENUE", 3);
        int contenders = 6;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            List<Callable<BackgroundJobStore.ClaimAttemptResult>> tasks = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                final String wId = "worker-" + i;
                tasks.add(() -> {
                    assertThat(startGate.await(5, TimeUnit.SECONDS)).isTrue();
                    return transactions.execute(() ->
                            jobStore.tryClaimForExecution(jobId, wId, mutableClock.instant(), Duration.ofSeconds(30))
                    );
                });
            }
            List<Future<BackgroundJobStore.ClaimAttemptResult>> futures = new ArrayList<>();
            for (Callable<BackgroundJobStore.ClaimAttemptResult> task : tasks) {
                futures.add(pool.submit(task));
            }
            startGate.countDown();

            int claimedCount = 0;
            int activeHeldCount = 0;
            for (Future<BackgroundJobStore.ClaimAttemptResult> f : futures) {
                BackgroundJobStore.ClaimAttemptResult res = f.get(5, TimeUnit.SECONDS);
                if (res.isClaimed()) {
                    claimedCount++;
                } else if (res.status() == BackgroundJobStore.ClaimStatus.ACTIVE_LEASE_HELD) {
                    activeHeldCount++;
                }
            }
            assertThat(claimedCount).isEqualTo(1);
            assertThat(activeHeldCount).isEqualTo(contenders - 1);
            assertThat(jobStore.findById(jobId).orElseThrow().attemptCount()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void heartbeatRenewalExtendsLeaseDeterministicallyAndRejectsStaleTokenAfterReclaim() {
        String jobId = insertQueuedReportJob("INVENTORY", 3);
        Instant t0 = mutableClock.instant();

        BackgroundJobStore.ClaimAttemptResult claimA = transactions.execute(() ->
                jobStore.tryClaimForExecution(jobId, "worker-A", t0, Duration.ofSeconds(30))
        );
        assertThat(claimA.isClaimed()).isTrue();
        String tokenA = claimA.claimToken();

        // Advance 20s (< 30s lease) and renew heartbeat -> lease pushed to t0 + 50s
        mutableClock.advance(Duration.ofSeconds(20));
        assertThat(jobService.renewJobLeaseOnce(jobId, tokenA)).isTrue();

        // At t0 + 35s (past original 30s, but < renewed 50s), Worker B STILL cannot reclaim!
        mutableClock.advance(Duration.ofSeconds(15));
        BackgroundJobStore.ClaimAttemptResult prematureB = transactions.execute(() ->
                jobStore.tryClaimForExecution(jobId, "worker-B", mutableClock.instant(), Duration.ofSeconds(30))
        );
        assertThat(prematureB.isClaimed()).isFalse();
        assertThat(prematureB.status()).isEqualTo(BackgroundJobStore.ClaimStatus.ACTIVE_LEASE_HELD);

        // Advance past renewed 50s lease (now at t0 + 55s) -> Worker B reclaims ownership!
        mutableClock.advance(Duration.ofSeconds(20));
        BackgroundJobStore.ClaimAttemptResult validB = transactions.execute(() ->
                jobStore.tryClaimForExecution(jobId, "worker-B", mutableClock.instant(), Duration.ofSeconds(30))
        );
        assertThat(validB.isClaimed()).isTrue();
        assertThat(validB.claimToken()).isNotEqualTo(tokenA);
        assertThat(validB.job().attemptCount()).isEqualTo(2);

        // Stale Worker A CANNOT renew lease, update progress, markFailed, or markSucceeded!
        assertThat(jobService.renewJobLeaseOnce(jobId, tokenA)).isFalse();
        Boolean staleProgress = transactions.execute(() ->
                jobStore.updateProgress(jobId, tokenA, 99, 99, 99, 0, mutableClock.instant(), mutableClock.instant().plusSeconds(30))
        );
        assertThat(staleProgress).isFalse();
        Boolean staleFail = transactions.execute(() ->
                jobStore.markFailed(jobId, tokenA, "stale error", mutableClock.instant())
        );
        assertThat(staleFail).isFalse();
        Boolean staleSuccess = transactions.execute(() ->
                jobStore.markSucceeded(jobId, tokenA, 1, 1, 1, 0, "reports/stale.csv", mutableClock.instant())
        );
        assertThat(staleSuccess).isFalse();
        assertThatThrownBy(() -> transactions.execute(() -> {
            jobStore.verifyActiveClaimForUpdate(jobId, tokenA);
            return null;
        })).isInstanceOf(LostJobOwnershipException.class);

        // Active owner Worker B completes cleanly
        Boolean validSuccess = transactions.execute(() ->
                jobStore.markSucceeded(jobId, validB.claimToken(), 1, 1, 1, 0, "reports/valid-B.csv", mutableClock.instant())
        );
        assertThat(validSuccess).isTrue();
        BackgroundJob finalJob = jobStore.findById(jobId).orElseThrow();
        assertThat(finalJob.status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
        assertThat(finalJob.resultObjectKey()).isEqualTo("reports/valid-B.csv");
        assertThat(finalJob.processedItems()).isEqualTo(1);
    }

    @Test
    void staleExportWorkerDoesNotOverwritePublishedReportAndCleansUpOrphanCandidateObject() throws Exception {
        String jobId = insertQueuedReportJob("REVENUE", 3);
        JobWorkQueuePort.JobClaimCheckMessage msg = reportClaim(jobId);

        CountDownLatch workerAReadingReport = new CountDownLatch(1);
        CountDownLatch releaseStaleWorkerA = new CountDownLatch(1);
        AtomicInteger callIdx = new AtomicInteger();

        reportHook.setOnEnter(() -> {
            if (callIdx.incrementAndGet() == 1) {
                workerAReadingReport.countDown();
                try {
                    assertThat(releaseStaleWorkerA.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<BackgroundJobService.ExecutionOutcome> futA =
                    pool.submit(() -> jobService.executeClaimedJob(msg, "worker-A", false));
            assertThat(workerAReadingReport.await(5, TimeUnit.SECONDS)).isTrue();
            String staleTokenA = jobStore.findById(jobId).orElseThrow().claimToken();

            // Worker A stalls past 30s lease; Worker B reclaims and publishes official export result!
            mutableClock.advance(Duration.ofSeconds(35));
            BackgroundJobService.ExecutionOutcome outB = jobService.executeClaimedJob(msg, "worker-B", false);
            assertThat(outB).isEqualTo(BackgroundJobService.ExecutionOutcome.COMPLETED);

            BackgroundJob afterB = jobStore.findById(jobId).orElseThrow();
            assertThat(afterB.status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
            String officialKeyB = afterB.resultObjectKey();
            assertThat(officialKeyB).contains("reports/" + jobId + "/attempt-2-");
            assertThat(storage.headObject("store-media", officialKeyB)).isPresent();

            // Now stale Worker A wakes up, writes its candidate S3 object, hits fencing check, and cleans up its orphan!
            releaseStaleWorkerA.countDown();
            BackgroundJobService.ExecutionOutcome outA = futA.get(5, TimeUnit.SECONDS);
            assertThat(outA).isEqualTo(BackgroundJobService.ExecutionOutcome.LOST_OWNERSHIP_FENCED);

            BackgroundJob finalState = jobStore.findById(jobId).orElseThrow();
            assertThat(finalState.status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
            assertThat(finalState.workerId()).isEqualTo("worker-B");
            assertThat(finalState.resultObjectKey()).isEqualTo(officialKeyB);

            // Official object B is intact and readable; Worker A's unlinked candidate object was cleaned up!
            try (InputStream in = storage.openObjectStream("store-media", officialKeyB)) {
                assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isNotEmpty();
            }
            String cleanTailA = staleTokenA.replaceAll("[^A-Za-z0-9]", "");
            String expectedOrphanKeyA = "reports/" + jobId + "/attempt-1-"
                    + cleanTailA.substring(cleanTailA.length() - 12) + "-revenue.csv";
            assertThat(storage.headObject("store-media", expectedOrphanKeyA)).isEmpty();

            // Only ONE REPORT_READY notification was persisted (no duplicate from fenced Worker A)!
            Integer notifCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM notifications WHERE reference_id = ? AND category = 'REPORT_READY'",
                    Integer.class,
                    jobId
            );
            assertThat(notifCount).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void workerCrashAfterBatchOneAndStaleResumeConservesExactProductsStockMovementsAndRowErrors() throws Exception {
        // 4-row CSV with batchSize=2:
        // Batch 1: line 2 valid (SKU-IMP-1, stock 10), line 3 invalid price (-100)
        // Batch 2: line 4 valid (SKU-IMP-2, stock 25), line 5 duplicate of line 2 (SKU-IMP-1)
        String csv = "sku,name,description,price,stockQuantity,status\n"
                + "SKU-IMP-1,Sản phẩm Batch 1,Desc 1,100000,10,ACTIVE\n"
                + "SKU-BAD-1,Giá âm,Desc bad,-100,5,ACTIVE\n"
                + "SKU-IMP-2,Sản phẩm Batch 2,Desc 2,200000,25,ACTIVE\n"
                + "SKU-IMP-1,Trùng Batch 1 ở Batch 2,Desc dup,100000,7,ACTIVE\n";

        byte[] csvBytes = csv.getBytes(StandardCharsets.UTF_8);
        String jobId = UUID.randomUUID().toString();
        String inputKey = "imports/admin-" + admin.id() + "/" + jobId + ".csv";
        String sha = BackgroundJobService.sha256Hex(csvBytes);
        storage.putObject("store-staging", inputKey, "text/csv", csvBytes);

        jobStore.insert(new BackgroundJob(
                jobId, BackgroundJobType.IMPORT_PRODUCTS, JobPriority.NORMAL, admin.id(),
                BackgroundJobStatus.QUEUED, "BATCH_PARTIAL_SUCCESS",
                inputKey, sha, null,
                0, 0, 0, 0, null, null, null,
                null, null, null,
                0, 3, null,
                mutableClock.instant(), null, null
        ));
        JobWorkQueuePort.JobClaimCheckMessage claim = new JobWorkQueuePort.JobClaimCheckMessage(
                jobId, BackgroundJobType.IMPORT_PRODUCTS, JobPriority.NORMAL, inputKey, admin.id(), sha
        );

        // Phase 1: Worker A commits Batch 1 (lines 2..3), then pauses past lease expiration while Worker B reclaims!
        CountDownLatch batchOneCommitted = new CountDownLatch(1);
        CountDownLatch allowStaleWorkerABatchTwo = new CountDownLatch(1);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<BackgroundJobService.ExecutionOutcome> futA = pool.submit(() ->
                    jobService.executeClaimedJob(claim, "worker-A", false, chunkIdx -> {
                        if (chunkIdx == 1) {
                            batchOneCommitted.countDown();
                            try {
                                assertThat(allowStaleWorkerABatchTwo.await(5, TimeUnit.SECONDS)).isTrue();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    })
            );
            assertThat(batchOneCommitted.await(5, TimeUnit.SECONDS)).isTrue();

            // Verify Batch 1 is genuinely committed in DB while job is RUNNING
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products WHERE sku = 'SKU-IMP-1'", Integer.class))
                    .isEqualTo(1);
            assertThat(jobStore.countRowErrors(jobId)).isEqualTo(1L);

            // Lease expires -> Worker B reclaims and replays full CSV idempotently to completion!
            mutableClock.advance(Duration.ofSeconds(35));
            BackgroundJobService.ExecutionOutcome outB = jobService.executeClaimedJob(claim, "worker-B", false);
            assertThat(outB).isEqualTo(BackgroundJobService.ExecutionOutcome.COMPLETED);

            // Stale Worker A wakes up and attempts to commit Batch 2 -> fenced before touching DB!
            allowStaleWorkerABatchTwo.countDown();
            assertThat(futA.get(5, TimeUnit.SECONDS))
                    .isEqualTo(BackgroundJobService.ExecutionOutcome.LOST_OWNERSHIP_FENCED);
        } finally {
            pool.shutdownNow();
        }

        // Invariant checks (F01.7 & F01.11):
        // - Exactly 2 products (`SKU-IMP-1` stock 10, `SKU-IMP-2` stock 25), total stock = 35 (NEVER doubled!)
        // - Exactly 2 OPENING_BALANCE inventory movements summing to 35
        // - Exactly 2 row errors (line 3 INVALID_PRICE, line 5 DUPLICATE_SKU_IN_FILE — NEVER doubled!)
        BackgroundJob done = jobStore.findById(jobId).orElseThrow();
        assertThat(done.status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
        assertThat(done.workerId()).isEqualTo("worker-B");
        assertThat(done.attemptCount()).isEqualTo(2);
        assertThat(done.totalItems()).isEqualTo(4);
        assertThat(done.processedItems()).isEqualTo(4);
        assertThat(done.succeededItems()).isEqualTo(2);
        assertThat(done.failedItems()).isEqualTo(2);

        Integer productCount = jdbc.queryForObject("SELECT COUNT(*) FROM products", Integer.class);
        Integer totalStock = jdbc.queryForObject("SELECT COALESCE(SUM(stock_quantity), 0) FROM products", Integer.class);
        Integer movementCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inventory_movements WHERE movement_type = 'OPENING_BALANCE'",
                Integer.class
        );
        Integer movementSum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity_change), 0) FROM inventory_movements WHERE movement_type = 'OPENING_BALANCE'",
                Integer.class
        );
        assertThat(productCount).isEqualTo(2);
        assertThat(totalStock).isEqualTo(35);
        assertThat(movementCount).isEqualTo(2);
        assertThat(movementSum).isEqualTo(35);
        assertThat(jobStore.countRowErrors(jobId)).isEqualTo(2L);
    }

    @Test
    void workerCrashAfterClaimAndCrashBeforeAckRecoverCleanlyWithoutLostOrDuplicateExecution() {
        // Case A: Worker A claims job then crashes immediately (before completing work or ACKing).
        // Independent recovery sweeper detects expired lease, resets job to QUEUED, and Worker B finishes it!
        String crashedJobId = insertQueuedReportJob("ORDERS", 3);
        BackgroundJobStore.ClaimAttemptResult firstClaim = transactions.execute(() ->
                jobStore.tryClaimForExecution(crashedJobId, "crashed-worker-A", mutableClock.instant(), Duration.ofSeconds(30))
        );
        assertThat(firstClaim.isClaimed()).isTrue();
        assertThat(jobStore.findById(crashedJobId).orElseThrow().status()).isEqualTo(BackgroundJobStatus.RUNNING);

        // Before lease expires, sweeper does NOT touch active running job
        assertThat(jobService.recoverExpiredRunningJobs(10)).isZero();

        // After 31s lease expires, sweeper recovers it and local/broker queue or Worker B executes it!
        mutableClock.advance(Duration.ofSeconds(31));
        assertThat(jobService.recoverExpiredRunningJobs(10)).isEqualTo(1);
        BackgroundJob recovered = jobStore.findById(crashedJobId).orElseThrow();
        assertThat(recovered.status()).isEqualTo(BackgroundJobStatus.QUEUED);
        assertThat(recovered.claimToken()).isNull();

        BackgroundJobService.ExecutionOutcome replayOut =
                jobService.executeClaimedJob(reportClaim(crashedJobId), "recovery-worker-B", false);
        assertThat(replayOut).isEqualTo(BackgroundJobService.ExecutionOutcome.COMPLETED);
        BackgroundJob finished = jobStore.findById(crashedJobId).orElseThrow();
        assertThat(finished.status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
        assertThat(finished.attemptCount()).isEqualTo(2);

        // Case B: Worker A committed SUCCEEDED in DB, then crashed before sending RabbitMQ basicAck!
        // Redelivered message on Worker C MUST be an idempotent no-op (`SKIPPED_ALREADY_TERMINAL`).
        AtomicInteger extraRuns = new AtomicInteger();
        reportHook.setOnEnter(extraRuns::incrementAndGet);
        assertThat(jobService.executeClaimedJob(reportClaim(crashedJobId), "redelivery-worker-C", false))
                .isEqualTo(BackgroundJobService.ExecutionOutcome.SKIPPED_ALREADY_TERMINAL);
        assertThat(extraRuns.get()).isZero();

        // Case C: CANCELLED job NEVER executes even if a message is already sitting in the queue!
        String cancelledJobId = insertQueuedReportJob("INVENTORY", 3);
        jobService.cancelQueuedJob(admin.email(), cancelledJobId);
        assertThat(jobService.executeClaimedJob(reportClaim(cancelledJobId), "worker-D", false))
                .isEqualTo(BackgroundJobService.ExecutionOutcome.SKIPPED_ALREADY_TERMINAL);
        assertThat(extraRuns.get()).isZero();
        assertThat(jobStore.findById(cancelledJobId).orElseThrow().status()).isEqualTo(BackgroundJobStatus.CANCELLED);
    }

    @Test
    void transientExecutionFailuresRetryWithinMaxAttemptsAndStopPermanentlyWhenExhausted() {
        String jobId = insertQueuedReportJob("TOP_PRODUCTS", 3);
        JobWorkQueuePort.JobClaimCheckMessage msg = reportClaim(jobId);

        reportHook.setOnEnter(() -> {
            throw new IllegalStateException("Simulated transient DB read failure");
        });

        // Attempt 1 fails -> released to QUEUED with nextAttemptAt = t0 + 50ms
        assertThatThrownBy(() -> jobService.executeClaimedJob(msg, "worker-1", false))
                .isInstanceOf(IllegalStateException.class);
        BackgroundJob after1 = jobStore.findById(jobId).orElseThrow();
        assertThat(after1.status()).isEqualTo(BackgroundJobStatus.QUEUED);
        assertThat(after1.attemptCount()).isEqualTo(1);
        assertThat(after1.nextAttemptAt()).isNotNull();

        // Immediate retry before backoff window is due -> SKIPPED_RETRY_NOT_DUE
        assertThat(jobService.executeClaimedJob(msg, "worker-2", false))
                .isEqualTo(BackgroundJobService.ExecutionOutcome.SKIPPED_RETRY_NOT_DUE);

        // Attempt 2 after backoff -> released to QUEUED (2 < 3)
        mutableClock.advance(Duration.ofMillis(100));
        assertThatThrownBy(() -> jobService.executeClaimedJob(msg, "worker-2", false))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jobStore.findById(jobId).orElseThrow().attemptCount()).isEqualTo(2);

        // Attempt 3 (== maxAttempts=3) fails -> transitions permanently to terminal FAILED (no infinite retry!)
        mutableClock.advance(Duration.ofMillis(200));
        assertThatThrownBy(() -> jobService.executeClaimedJob(msg, "worker-3", false))
                .isInstanceOf(IllegalStateException.class);

        BackgroundJob terminalFailed = jobStore.findById(jobId).orElseThrow();
        assertThat(terminalFailed.status()).isEqualTo(BackgroundJobStatus.FAILED);
        assertThat(terminalFailed.attemptCount()).isEqualTo(3);
        assertThat(terminalFailed.nextAttemptAt()).isNull();
        assertThat(jobService.isTerminalJob(jobId)).isTrue();

        // Any subsequent redelivery is rejected as ALREADY_TERMINAL without running reportHook!
        AtomicInteger postTerminalCalls = new AtomicInteger();
        reportHook.setOnEnter(postTerminalCalls::incrementAndGet);
        mutableClock.advance(Duration.ofMinutes(5));
        assertThat(jobService.executeClaimedJob(msg, "worker-4", false))
                .isEqualTo(BackgroundJobService.ExecutionOutcome.SKIPPED_ALREADY_TERMINAL);
        assertThat(postTerminalCalls.get()).isZero();
    }

    private String insertQueuedReportJob(String reportType, int maxAttempts) {
        String jobId = UUID.randomUUID().toString();
        jobStore.insert(new BackgroundJob(
                jobId,
                BackgroundJobType.EXPORT_SALES_REPORT,
                JobPriority.NORMAL,
                admin.id(),
                BackgroundJobStatus.QUEUED,
                "REPORT_SNAPSHOT",
                null, null, reportType,
                1, 0, 0, 0,
                null, null, null,
                null, null, null,
                0, maxAttempts, null,
                mutableClock.instant(), null, null
        ));
        return jobId;
    }

    private JobWorkQueuePort.JobClaimCheckMessage reportClaim(String jobId) {
        return new JobWorkQueuePort.JobClaimCheckMessage(
                jobId, BackgroundJobType.EXPORT_SALES_REPORT, JobPriority.NORMAL, null, admin.id(), null
        );
    }
}
