package vn.edu.sales.application.service;

import vn.edu.sales.application.pipeline.ProductImportPipeline;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.JobWorkQueuePort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ProductImportBatchPort;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.ReportDataReadPort;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ForbiddenOperationException;
import vn.edu.sales.domain.exception.LostJobOwnershipException;
import vn.edu.sales.domain.exception.QueueBackpressureException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.BackgroundJobStatus;
import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.ImportRowError;
import vn.edu.sales.domain.model.JobPriority;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

public class BackgroundJobService implements AutoCloseable {
    private static final Set<String> VALID_REPORT_TYPES = Set.of("REVENUE", "ORDERS", "INVENTORY", "TOP_PRODUCTS");
    private static final Duration DEFAULT_LEASE_DURATION = Duration.ofSeconds(30);
    private static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(8);
    private static final long DEFAULT_RETRY_BACKOFF_MS = 100L;
    private static final int DEFAULT_MAX_OUTBOX_BACKLOG = 2000;

    public enum ExecutionOutcome {
        COMPLETED,
        SKIPPED_ACTIVE_LEASE_HELD,
        SKIPPED_RETRY_NOT_DUE,
        SKIPPED_ALREADY_TERMINAL,
        SKIPPED_MAX_ATTEMPTS_EXHAUSTED,
        SKIPPED_NOT_FOUND,
        LOST_OWNERSHIP_FENCED
    }

    private final BackgroundJobStore jobStore;
    private final JobWorkQueuePort workQueue;
    private final ObjectStoragePort storage;
    private final ProductImportBatchPort importBatchPort;
    private final ReportDataReadPort reportReadPort;
    private final NotificationService notifications;
    private final UserRepository users;
    private final TransactionRunner transactions;
    private final ProductReadCache productCache;
    private final DomainEventOutboxPort outbox;
    private final String stagingBucket;
    private final String verifiedBucket;
    private final Duration uploadTtl;
    private final Duration downloadTtl;
    private final long maxCsvBytes;
    private final int maxActiveJobs;
    private final int maxOutboxBacklog;
    private final int importBatchSize;
    private final Duration leaseDuration;
    private final Duration heartbeatInterval;
    private final int defaultMaxAttempts;
    private final long retryBackoffBaseMs;
    private final Clock clock;
    private final ScheduledExecutorService heartbeatScheduler;

    public BackgroundJobService(
            BackgroundJobStore jobStore,
            JobWorkQueuePort workQueue,
            ObjectStoragePort storage,
            ProductImportBatchPort importBatchPort,
            ReportDataReadPort reportReadPort,
            NotificationService notifications,
            UserRepository users,
            TransactionRunner transactions,
            ProductReadCache productCache,
            String stagingBucket,
            String verifiedBucket,
            Duration uploadTtl,
            Duration downloadTtl,
            long maxCsvBytes,
            int maxActiveJobs,
            int importBatchSize
    ) {
        this(
                jobStore,
                workQueue,
                storage,
                importBatchPort,
                reportReadPort,
                notifications,
                users,
                transactions,
                productCache,
                null,
                stagingBucket,
                verifiedBucket,
                uploadTtl,
                downloadTtl,
                maxCsvBytes,
                maxActiveJobs,
                importBatchSize,
                DEFAULT_LEASE_DURATION,
                DEFAULT_HEARTBEAT_INTERVAL,
                BackgroundJob.DEFAULT_MAX_ATTEMPTS,
                DEFAULT_RETRY_BACKOFF_MS,
                Clock.systemUTC()
        );
    }

    public BackgroundJobService(
            BackgroundJobStore jobStore,
            JobWorkQueuePort workQueue,
            ObjectStoragePort storage,
            ProductImportBatchPort importBatchPort,
            ReportDataReadPort reportReadPort,
            NotificationService notifications,
            UserRepository users,
            TransactionRunner transactions,
            ProductReadCache productCache,
            String stagingBucket,
            String verifiedBucket,
            Duration uploadTtl,
            Duration downloadTtl,
            long maxCsvBytes,
            int maxActiveJobs,
            int importBatchSize,
            Clock clock
    ) {
        this(
                jobStore,
                workQueue,
                storage,
                importBatchPort,
                reportReadPort,
                notifications,
                users,
                transactions,
                productCache,
                null,
                stagingBucket,
                verifiedBucket,
                uploadTtl,
                downloadTtl,
                maxCsvBytes,
                maxActiveJobs,
                importBatchSize,
                DEFAULT_LEASE_DURATION,
                DEFAULT_HEARTBEAT_INTERVAL,
                BackgroundJob.DEFAULT_MAX_ATTEMPTS,
                DEFAULT_RETRY_BACKOFF_MS,
                clock
        );
    }

    public BackgroundJobService(
            BackgroundJobStore jobStore,
            JobWorkQueuePort workQueue,
            ObjectStoragePort storage,
            ProductImportBatchPort importBatchPort,
            ReportDataReadPort reportReadPort,
            NotificationService notifications,
            UserRepository users,
            TransactionRunner transactions,
            ProductReadCache productCache,
            DomainEventOutboxPort outbox,
            String stagingBucket,
            String verifiedBucket,
            Duration uploadTtl,
            Duration downloadTtl,
            long maxCsvBytes,
            int maxActiveJobs,
            int importBatchSize,
            Duration leaseDuration,
            Duration heartbeatInterval,
            int defaultMaxAttempts,
            long retryBackoffBaseMs,
            Clock clock
    ) {
        this(
                jobStore,
                workQueue,
                storage,
                importBatchPort,
                reportReadPort,
                notifications,
                users,
                transactions,
                productCache,
                outbox,
                stagingBucket,
                verifiedBucket,
                uploadTtl,
                downloadTtl,
                maxCsvBytes,
                maxActiveJobs,
                DEFAULT_MAX_OUTBOX_BACKLOG,
                importBatchSize,
                leaseDuration,
                heartbeatInterval,
                defaultMaxAttempts,
                retryBackoffBaseMs,
                clock
        );
    }

    public BackgroundJobService(
            BackgroundJobStore jobStore,
            JobWorkQueuePort workQueue,
            ObjectStoragePort storage,
            ProductImportBatchPort importBatchPort,
            ReportDataReadPort reportReadPort,
            NotificationService notifications,
            UserRepository users,
            TransactionRunner transactions,
            ProductReadCache productCache,
            DomainEventOutboxPort outbox,
            String stagingBucket,
            String verifiedBucket,
            Duration uploadTtl,
            Duration downloadTtl,
            long maxCsvBytes,
            int maxActiveJobs,
            int maxOutboxBacklog,
            int importBatchSize,
            Duration leaseDuration,
            Duration heartbeatInterval,
            int defaultMaxAttempts,
            long retryBackoffBaseMs,
            Clock clock
    ) {
        this.jobStore = jobStore;
        this.workQueue = workQueue;
        this.storage = storage;
        this.importBatchPort = importBatchPort;
        this.reportReadPort = reportReadPort;
        this.notifications = notifications;
        this.users = users;
        this.transactions = transactions;
        this.productCache = productCache;
        this.outbox = outbox;
        this.stagingBucket = stagingBucket;
        this.verifiedBucket = verifiedBucket;
        this.uploadTtl = uploadTtl;
        this.downloadTtl = downloadTtl;
        this.maxCsvBytes = maxCsvBytes;
        this.maxActiveJobs = Math.max(1, maxActiveJobs);
        this.maxOutboxBacklog = Math.max(1, maxOutboxBacklog);
        this.importBatchSize = Math.max(1, importBatchSize);
        this.leaseDuration = (leaseDuration != null && !leaseDuration.isZero() && !leaseDuration.isNegative())
                ? leaseDuration
                : DEFAULT_LEASE_DURATION;
        this.heartbeatInterval = (heartbeatInterval != null && !heartbeatInterval.isZero() && !heartbeatInterval.isNegative())
                ? heartbeatInterval
                : DEFAULT_HEARTBEAT_INTERVAL;
        this.defaultMaxAttempts = Math.max(1, defaultMaxAttempts);
        this.retryBackoffBaseMs = Math.max(0L, retryBackoffBaseMs);
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "bg-job-lease-heartbeat");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public void close() {
        heartbeatScheduler.shutdownNow();
    }

    public CsvUploadIntent createCsvImportUploadIntent(String actorEmail, String fileName, long sizeBytes) {
        User admin = requireActiveAdmin(actorEmail);
        if (sizeBytes <= 0 || sizeBytes > maxCsvBytes) {
            throw new IllegalArgumentException("Kích thước tệp CSV phải từ 1 byte đến tối đa " + maxCsvBytes + " bytes");
        }
        String uploadId = UUID.randomUUID().toString();
        String objectKey = "imports/admin-" + admin.id() + "/" + uploadId + ".csv";
        ObjectStoragePort.PresignedUpload presigned = storage.presignUpload(
                stagingBucket, objectKey, "text/csv", uploadTtl
        );
        return new CsvUploadIntent(
                uploadId,
                objectKey,
                presigned.uploadUrl(),
                presigned.expiresInSeconds(),
                presigned.requiredHeaders()
        );
    }

    public AcceptedJob submitImportJob(
            String actorEmail,
            String objectKey,
            String csvContent,
            String expectedChecksum,
            JobPriority requestedPriority
    ) {
        User admin = requireActiveAdmin(actorEmail);
        JobPriority priority = requestedPriority != null ? requestedPriority : JobPriority.NORMAL;
        enforceAdmissionBackpressure(priority);

        String jobId = UUID.randomUUID().toString();
        String claimObjectKey;
        String checksum = expectedChecksum != null && !expectedChecksum.isBlank()
                ? expectedChecksum.trim().toLowerCase(Locale.ROOT)
                : null;

        if (csvContent != null && !csvContent.isBlank()) {
            byte[] bytes = csvContent.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > maxCsvBytes) {
                throw new IllegalArgumentException("Nội dung CSV vượt giới hạn " + maxCsvBytes + " bytes");
            }
            claimObjectKey = "imports/admin-" + admin.id() + "/" + jobId + ".csv";
            String computed = sha256Hex(bytes);
            if (checksum != null && !checksum.equals(computed)) {
                throw new IllegalArgumentException("Checksum SHA-256 không khớp nội dung CSV");
            }
            checksum = computed;
            storage.putObject(stagingBucket, claimObjectKey, "text/csv", bytes);
        } else if (objectKey != null && !objectKey.isBlank()) {
            String trimmedKey = objectKey.trim();
            String requiredPrefix = "imports/admin-" + admin.id() + "/";
            if (!trimmedKey.startsWith(requiredPrefix) || trimmedKey.contains("..")) {
                throw new ForbiddenOperationException("Object key import không thuộc quyền sở hữu của quản trị viên hiện tại");
            }
            ObjectStoragePort.StoredObjectMeta meta = storage.headObject(stagingBucket, trimmedKey)
                    .orElseThrow(() -> new BusinessConflictException("Tệp CSV chưa được tải lên Object Storage"));
            if (meta.sizeBytes() <= 0 || meta.sizeBytes() > maxCsvBytes) {
                throw new IllegalArgumentException("Kích thước tệp CSV trên Object Storage không hợp lệ");
            }
            claimObjectKey = trimmedKey;
        } else {
            throw new IllegalArgumentException("Cần cung cấp objectKey (Claim Check) hoặc csvContent");
        }

        Instant now = Instant.now(clock);
        BackgroundJob job = new BackgroundJob(
                jobId,
                BackgroundJobType.IMPORT_PRODUCTS,
                priority,
                admin.id(),
                BackgroundJobStatus.QUEUED,
                "BATCH_PARTIAL_SUCCESS",
                claimObjectKey,
                checksum,
                null,
                0, 0, 0, 0,
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                defaultMaxAttempts,
                null,
                now,
                null,
                null
        );

        JobWorkQueuePort.JobClaimCheckMessage claimMsg = new JobWorkQueuePort.JobClaimCheckMessage(
                jobId,
                BackgroundJobType.IMPORT_PRODUCTS,
                priority,
                claimObjectKey,
                admin.id(),
                checksum
        );
        persistJobAndDispatchIntent(job, claimMsg);

        return new AcceptedJob(jobId, BackgroundJobStatus.QUEUED.name(), "/api/admin/import-jobs/" + jobId);
    }

    public AcceptedJob submitReportExportJob(
            String actorEmail,
            String reportType,
            JobPriority requestedPriority
    ) {
        User admin = requireActiveAdmin(actorEmail);
        String normalizedType = reportType == null ? "" : reportType.trim().toUpperCase(Locale.ROOT);
        if (!VALID_REPORT_TYPES.contains(normalizedType)) {
            throw new IllegalArgumentException("Loại báo cáo không hợp lệ (hỗ trợ REVENUE, ORDERS, INVENTORY, TOP_PRODUCTS)");
        }
        JobPriority priority = requestedPriority != null ? requestedPriority : JobPriority.LOW;
        enforceAdmissionBackpressure(priority);

        String jobId = UUID.randomUUID().toString();
        Instant now = Instant.now(clock);
        BackgroundJob job = new BackgroundJob(
                jobId,
                BackgroundJobType.EXPORT_SALES_REPORT,
                priority,
                admin.id(),
                BackgroundJobStatus.QUEUED,
                "REPORT_SNAPSHOT",
                null,
                null,
                normalizedType,
                1, 0, 0, 0,
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                defaultMaxAttempts,
                null,
                now,
                null,
                null
        );
        JobWorkQueuePort.JobClaimCheckMessage claimMsg = new JobWorkQueuePort.JobClaimCheckMessage(
                jobId,
                BackgroundJobType.EXPORT_SALES_REPORT,
                priority,
                null,
                admin.id(),
                null
        );
        persistJobAndDispatchIntent(job, claimMsg);

        return new AcceptedJob(jobId, BackgroundJobStatus.QUEUED.name(), "/api/admin/jobs/" + jobId);
    }

    /**
     * Submits a HIGH-priority urgent notification/invoice background job (used both in production
     * urgent alerts/invoices and in Priority Queue vs FIFO benchmarking BM-P3-05).
     */
    public AcceptedJob submitPriorityJob(
            String actorEmail,
            BackgroundJobType jobType,
            JobPriority priority,
            String parameter
    ) {
        User admin = requireActiveAdmin(actorEmail);
        if (jobType != BackgroundJobType.SEND_NOTIFICATION && jobType != BackgroundJobType.GENERATE_ORDER_INVOICE) {
            throw new IllegalArgumentException("Loại tác vụ ưu tiên không hợp lệ: " + jobType);
        }
        JobPriority effectivePriority = priority != null
                ? priority
                : (jobType == BackgroundJobType.SEND_NOTIFICATION ? JobPriority.HIGH : JobPriority.NORMAL);
        enforceAdmissionBackpressure(effectivePriority);

        String jobId = UUID.randomUUID().toString();
        Instant now = Instant.now(clock);
        BackgroundJob job = new BackgroundJob(
                jobId,
                jobType,
                effectivePriority,
                admin.id(),
                BackgroundJobStatus.QUEUED,
                "IDEMPOTENT_EXECUTION",
                null,
                null,
                parameter != null ? parameter.trim() : "",
                1, 0, 0, 0,
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                defaultMaxAttempts,
                null,
                now,
                null,
                null
        );
        JobWorkQueuePort.JobClaimCheckMessage claimMsg = new JobWorkQueuePort.JobClaimCheckMessage(
                jobId,
                jobType,
                effectivePriority,
                null,
                admin.id(),
                null
        );
        persistJobAndDispatchIntent(job, claimMsg);
        return new AcceptedJob(jobId, BackgroundJobStatus.QUEUED.name(), "/api/admin/jobs/" + jobId);
    }

    public JobDetailView getJobDetail(String actorEmail, String jobId) {
        requireActiveAdmin(actorEmail);
        BackgroundJob job = jobStore.findById(jobId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy background job: " + jobId));
        return toJobDetailView(job);
    }

    public JobPage listJobs(String actorEmail, int page, int size) {
        requireActiveAdmin(actorEmail);
        if (page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("page phải >= 0 và size trong khoảng 1-100");
        }
        List<JobDetailView> items = jobStore.findRecent(page, size).stream()
                .map(this::toJobDetailView)
                .toList();
        long total = jobStore.countAll();
        int totalPages = total == 0 ? 0 : (int) ((total + size - 1) / size);
        return new JobPage(items, page, size, total, totalPages);
    }

    public RowErrorPage listImportRowErrors(String actorEmail, String jobId, int page, int size) {
        requireActiveAdmin(actorEmail);
        if (page < 0 || size < 1 || size > 200) {
            throw new IllegalArgumentException("page phải >= 0 và size trong khoảng 1-200");
        }
        jobStore.findById(jobId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy import job: " + jobId));
        List<ImportRowError> errors = jobStore.findRowErrors(jobId, page, size);
        long total = jobStore.countRowErrors(jobId);
        int totalPages = total == 0 ? 0 : (int) ((total + size - 1) / size);
        return new RowErrorPage(errors, page, size, total, totalPages);
    }

    public JobDetailView cancelQueuedJob(String actorEmail, String jobId) {
        requireActiveAdmin(actorEmail);
        BackgroundJob job = jobStore.findById(jobId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy job: " + jobId));
        if (job.status().isTerminal()) {
            throw new BusinessConflictException("Không thể hủy job đã kết thúc (" + job.status() + ")");
        }
        boolean cancelled = transactions.execute(() -> jobStore.tryCancelQueued(jobId, Instant.now(clock)));
        if (!cancelled) {
            throw new BusinessConflictException("Job đang được worker xử lý hoặc đã hoàn tất, không thể hủy");
        }
        return getJobDetail(actorEmail, jobId);
    }

    public JobQueueTelemetryView getQueueTelemetry(String actorEmail) {
        requireActiveAdmin(actorEmail);
        return internalQueueTelemetry();
    }

    public JobQueueTelemetryView internalQueueTelemetry() {
        JobWorkQueuePort.QueueTelemetrySnapshot snap = workQueue.queueTelemetry();
        long activeJobsInDb = jobStore.countActiveJobs();
        Instant now = Instant.now(clock);
        Long oldestAgeMs = jobStore.findOldestQueuedCreatedAt()
                .map(createdAt -> Math.max(0L, Duration.between(createdAt, now).toMillis()))
                .orElse(0L);
        return new JobQueueTelemetryView(
                snap.workerBrokerEnabled(),
                snap.activeWorkers(),
                activeJobsInDb,
                oldestAgeMs,
                snap.queueDepths(),
                snap.dlqDepths(),
                snap.jobsCompletedCount(),
                snap.jobsFailedCount()
        );
    }

    /**
     * Isolated synchronous execution on the HTTP thread for A/B benchmarking:
     * - BM-P3-03: Synchronous execution vs Queue-Based Load Leveling
     * - BM-P3-06: Row-by-row import vs Streaming Batch Pipes-and-Filters pipeline
     */
    public JobDetailView executeSynchronousJobForBenchmark(
            String actorEmail,
            BackgroundJobType jobType,
            String objectKey,
            String csvContent,
            String reportType,
            boolean rowByRowImportMode,
            long simulatedWorkDelayMs
    ) {
        User admin = requireActiveAdmin(actorEmail);
        String jobId = UUID.randomUUID().toString();
        Instant now = Instant.now(clock);

        String claimKey = null;
        String checksum = null;
        String params = null;
        String policy = "SYNC_BENCHMARK";

        if (jobType == BackgroundJobType.IMPORT_PRODUCTS) {
            policy = rowByRowImportMode ? "ROW_BY_ROW_SYNC" : "BATCH_PARTIAL_SUCCESS";
            if (csvContent != null && !csvContent.isBlank()) {
                byte[] bytes = csvContent.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > maxCsvBytes) {
                    throw new IllegalArgumentException("Nội dung CSV vượt giới hạn " + maxCsvBytes + " bytes");
                }
                claimKey = "imports/admin-" + admin.id() + "/" + jobId + ".csv";
                checksum = sha256Hex(bytes);
                storage.putObject(stagingBucket, claimKey, "text/csv", bytes);
            } else if (objectKey != null && !objectKey.isBlank()) {
                String trimmedKey = objectKey.trim();
                String requiredPrefix = "imports/admin-" + admin.id() + "/";
                if (!trimmedKey.startsWith(requiredPrefix) || trimmedKey.contains("..")) {
                    throw new ForbiddenOperationException("Object key import không thuộc quyền sở hữu của quản trị viên hiện tại");
                }
                claimKey = trimmedKey;
            } else {
                throw new IllegalArgumentException("Cần cung cấp objectKey hoặc csvContent");
            }
        } else if (jobType == BackgroundJobType.EXPORT_SALES_REPORT) {
            String normalizedType = reportType == null ? "REVENUE" : reportType.trim().toUpperCase(Locale.ROOT);
            if (!VALID_REPORT_TYPES.contains(normalizedType)) {
                throw new IllegalArgumentException("Loại báo cáo không hợp lệ: " + reportType);
            }
            params = normalizedType;
            policy = "REPORT_SNAPSHOT";
        } else {
            throw new IllegalArgumentException("Benchmark đồng bộ chỉ hỗ trợ IMPORT_PRODUCTS hoặc EXPORT_SALES_REPORT");
        }

        BackgroundJob job = new BackgroundJob(
                jobId,
                jobType,
                JobPriority.NORMAL,
                admin.id(),
                BackgroundJobStatus.QUEUED,
                policy,
                claimKey,
                checksum,
                params,
                jobType == BackgroundJobType.EXPORT_SALES_REPORT ? 1 : 0,
                0, 0, 0,
                null, null, null,
                null, null, null,
                0, 1, null,
                now, null, null
        );
        transactions.execute(() -> {
            jobStore.insert(job);
            return null;
        });

        if (simulatedWorkDelayMs > 0) {
            try {
                Thread.sleep(simulatedWorkDelayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }

        executeClaimedJob(
                new JobWorkQueuePort.JobClaimCheckMessage(
                        jobId, jobType, JobPriority.NORMAL, claimKey, admin.id(), checksum
                ),
                "sync-http:" + Thread.currentThread().getName(),
                rowByRowImportMode
        );
        return getJobDetail(actorEmail, jobId);
    }

    public boolean isTerminalJob(String jobId) {
        return jobStore.findById(jobId)
                .map(j -> j.status() == BackgroundJobStatus.SUCCEEDED
                        || j.status() == BackgroundJobStatus.CANCELLED
                        || (j.status() == BackgroundJobStatus.FAILED
                            && (j.nextAttemptAt() == null || j.attemptCount() >= j.maxAttempts())))
                .orElse(true);
    }

    public boolean renewJobLeaseOnce(String jobId, String claimToken) {
        Instant now = Instant.now(clock);
        return transactions.execute(() ->
                jobStore.renewLease(jobId, claimToken, now, now.plus(leaseDuration))
        );
    }

    private void persistJobAndDispatchIntent(
            BackgroundJob job,
            JobWorkQueuePort.JobClaimCheckMessage claimMsg
    ) {
        if (workQueue.isBrokerEnabled()) {
            if (outbox == null) {
                throw new IllegalStateException("Chế độ RabbitMQ broker yêu cầu DomainEventOutboxPort để bảo đảm durable dispatch");
            }
            String targetQueue = workQueue.resolveTargetQueue(job.priority());
            transactions.execute(() -> {
                jobStore.insert(job);
                outbox.enqueueJobDispatch(claimMsg, targetQueue);
                return null;
            });
            workQueue.tryTriggerImmediateDispatch();
        } else {
            transactions.execute(() -> {
                jobStore.insert(job);
                return null;
            });
            workQueue.enqueueClaimCheck(claimMsg);
        }
    }

    /**
     * Recover expired executions and retries whose original delivery may already be acknowledged.
     * Re-queues jobs that still have remaining retry budget and marks exhausted jobs terminal {@code FAILED}.
     */
    public int recoverExpiredRunningJobs(int batchLimit) {
        Instant now = Instant.now(clock);
        boolean brokerDispatch = workQueue.isBrokerEnabled();
        if (brokerDispatch && outbox == null) {
            throw new IllegalStateException("Chế độ RabbitMQ broker yêu cầu DomainEventOutboxPort để phục hồi job");
        }
        List<JobWorkQueuePort.JobClaimCheckMessage> toRedispatch = transactions.execute(() -> {
            List<BackgroundJob> expired = jobStore.findExpiredRunningJobsForUpdate(now, Math.max(1, batchLimit));
            List<JobWorkQueuePort.JobClaimCheckMessage> recovered = new ArrayList<>();
            for (BackgroundJob due : jobStore.claimDueRetries(now, Math.max(1, batchLimit))) {
                recovered.add(toClaimCheckMessage(due));
            }
            for (BackgroundJob stale : expired) {
                if (stale.attemptCount() >= stale.maxAttempts()) {
                    jobStore.failExpiredRunningJobExhausted(
                            stale.jobId(),
                            stale.claimToken(),
                            "Worker lease hết hạn sau tối đa " + stale.maxAttempts() + " lần thực thi",
                            now
                    );
                } else {
                    boolean moved = jobStore.recoverExpiredRunningJobToQueued(
                            stale.jobId(),
                            stale.claimToken(),
                            "Phục hồi job sau khi worker cũ hết hạn lease (attempt " + stale.attemptCount() + ")",
                            now
                    );
                    if (moved) {
                        recovered.add(toClaimCheckMessage(stale));
                    }
                }
            }
            if (brokerDispatch) {
                for (var msg : recovered) {
                    outbox.enqueueJobDispatch(msg, workQueue.resolveTargetQueue(msg.priority()));
                }
            }
            return recovered;
        });

        if (!toRedispatch.isEmpty()) {
            if (brokerDispatch) {
                workQueue.tryTriggerImmediateDispatch();
            } else {
                for (JobWorkQueuePort.JobClaimCheckMessage msg : toRedispatch) {
                    workQueue.enqueueClaimCheck(msg);
                }
            }
        }
        return toRedispatch.size();
    }

    /**
     * Worker execution entry point invoked by Competing Consumers ({@code RabbitJobWorkerCoordinator})
     * or isolated synchronous benchmark paths ({@code BM-P3-03}, {@code BM-P3-06}).
     */
    public ExecutionOutcome executeClaimedJob(
            JobWorkQueuePort.JobClaimCheckMessage claim,
            String workerId,
            boolean rowByRowImportBenchmarkMode
    ) {
        return executeClaimedJob(claim, workerId, rowByRowImportBenchmarkMode, null);
    }

    public ExecutionOutcome executeClaimedJob(
            JobWorkQueuePort.JobClaimCheckMessage claim,
            String workerId,
            boolean rowByRowImportBenchmarkMode,
            IntConsumer afterImportChunkObserver
    ) {
        Instant claimNow = Instant.now(clock);
        BackgroundJobStore.ClaimAttemptResult claimRes = transactions.execute(() ->
                jobStore.tryClaimForExecution(claim.jobId(), workerId, claimNow, leaseDuration)
        );
        if (!claimRes.isClaimed()) {
            return switch (claimRes.status()) {
                case ACTIVE_LEASE_HELD -> ExecutionOutcome.SKIPPED_ACTIVE_LEASE_HELD;
                case RETRY_NOT_DUE -> ExecutionOutcome.SKIPPED_RETRY_NOT_DUE;
                case ALREADY_TERMINAL -> ExecutionOutcome.SKIPPED_ALREADY_TERMINAL;
                case MAX_ATTEMPTS_EXHAUSTED -> ExecutionOutcome.SKIPPED_MAX_ATTEMPTS_EXHAUSTED;
                case NOT_FOUND -> ExecutionOutcome.SKIPPED_NOT_FOUND;
                case CLAIMED -> throw new IllegalStateException("Unexpected CLAIMED state without token");
            };
        }

        String claimToken = claimRes.claimToken();
        BackgroundJob job = claimRes.job();
        AtomicBoolean ownershipLost = new AtomicBoolean(false);
        ScheduledFuture<?> heartbeatTask = startLeaseHeartbeat(job.jobId(), claimToken, ownershipLost);

        try {
            switch (job.jobType()) {
                case IMPORT_PRODUCTS -> runImportJob(
                        job, claim, claimToken, ownershipLost, rowByRowImportBenchmarkMode, afterImportChunkObserver
                );
                case EXPORT_SALES_REPORT -> runReportExportJob(job, claimToken, ownershipLost);
                case GENERATE_ORDER_INVOICE -> runInvoiceJob(job, claimToken, ownershipLost);
                case SEND_NOTIFICATION -> runHighPriorityNotificationJob(job, claimToken, ownershipLost);
                case PROCESS_PRODUCT_IMAGE -> throw new PermanentJobValidationException("Unsupported standalone image job");
            }
            return ExecutionOutcome.COMPLETED;
        } catch (LostJobOwnershipException fenced) {
            return ExecutionOutcome.LOST_OWNERSHIP_FENCED;
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            Instant failNow = Instant.now(clock);
            boolean terminalFailure = isPermanentValidationError(ex) || job.attemptCount() >= job.maxAttempts();
            transactions.execute(() -> {
                if (terminalFailure) {
                    jobStore.markFailed(job.jobId(), claimToken, msg, failNow);
                } else {
                    Instant nextAttemptAt = failNow.plusMillis(retryBackoffBaseMs * Math.max(1, job.attemptCount()));
                    jobStore.releaseForRetry(job.jobId(), claimToken, msg, nextAttemptAt);
                }
                return null;
            });
            throw (ex instanceof RuntimeException re) ? re : new IllegalStateException(msg, ex);
        } finally {
            heartbeatTask.cancel(false);
        }
    }

    private ScheduledFuture<?> startLeaseHeartbeat(
            String jobId,
            String claimToken,
            AtomicBoolean ownershipLost
    ) {
        long intervalMs = Math.max(25L, heartbeatInterval.toMillis());
        return heartbeatScheduler.scheduleAtFixedRate(() -> {
            if (ownershipLost.get()) {
                return;
            }
            try {
                boolean renewed = renewJobLeaseOnce(jobId, claimToken);
                if (!renewed) {
                    ownershipLost.set(true);
                }
            } catch (RuntimeException ignored) {
                // Transient DB hiccup; fenced writes remain authoritative
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void runImportJob(
            BackgroundJob job,
            JobWorkQueuePort.JobClaimCheckMessage claim,
            String claimToken,
            AtomicBoolean ownershipLost,
            boolean rowByRowMode,
            IntConsumer afterChunkObserver
    ) throws Exception {
        String key = claim.objectKey() != null ? claim.objectKey() : job.inputObjectKey();
        if (key == null || key.isBlank()) {
            throw new PermanentJobValidationException("Import job thiếu Claim Check objectKey");
        }

        checkOwnershipNotLost(job.jobId(), ownershipLost);
        String expectedSha = claim.checksum() != null ? claim.checksum() : job.inputChecksum();
        byte[] allBytes;
        try (InputStream checkStream = storage.openObjectStream(stagingBucket, key)) {
            allBytes = readBoundedBytes(checkStream, maxCsvBytes);
        }
        if (expectedSha != null && !expectedSha.isBlank()) {
            String actualSha = sha256Hex(allBytes);
            if (!expectedSha.equalsIgnoreCase(actualSha)) {
                throw new PermanentJobValidationException("Checksum SHA-256 tệp CSV không khớp trên Object Storage");
            }
        }

        checkOwnershipNotLost(job.jobId(), ownershipLost);
        IntConsumer guardedObserver = chunkIdx -> {
            checkOwnershipNotLost(job.jobId(), ownershipLost);
            if (afterChunkObserver != null) {
                afterChunkObserver.accept(chunkIdx);
            }
        };

        ProductImportPipeline pipeline = new ProductImportPipeline(
                importBatchPort,
                jobStore,
                productCache,
                transactions,
                clock,
                leaseDuration,
                importBatchSize,
                guardedObserver
        );
        ProductImportPipeline.PipelineExecutionResult res;
        try (InputStream stream = new ByteArrayInputStream(allBytes)) {
            res = pipeline.execute(job.jobId(), claimToken, job.ownerUserId(), stream, rowByRowMode);
        }

        checkOwnershipNotLost(job.jobId(), ownershipLost);
        String candidateReportKey = "imports/results/" + job.jobId()
                + "/attempt-" + shortAttemptTag(claimToken, job.attemptCount()) + "-report.csv";
        storage.putObject(
                verifiedBucket,
                candidateReportKey,
                "text/csv",
                res.reportCsv().getBytes(StandardCharsets.UTF_8)
        );

        boolean linked = false;
        try {
            Instant completedAt = Instant.now(clock);
            Boolean won = transactions.execute(() -> {
                boolean updated = jobStore.markSucceeded(
                        job.jobId(),
                        claimToken,
                        res.totalRows(),
                        res.totalRows(),
                        res.succeededRows(),
                        res.failedRows(),
                        candidateReportKey,
                        completedAt
                );
                if (!updated) {
                    return Boolean.FALSE;
                }
                notifications.notifyUser(
                        job.ownerUserId(),
                        "IMPORT_COMPLETED",
                        "Import CSV hoàn tất (" + res.succeededRows() + "/" + res.totalRows() + " thành công)",
                        "Tác vụ import #" + shortJobId(job.jobId()) + ": "
                                + res.succeededRows() + " sản phẩm thành công, " + res.failedRows() + " dòng lỗi.",
                        "JOB",
                        job.jobId(),
                        job.jobId(),
                        "JOB-DONE"
                );
                if (outbox != null && res.succeededRows() > 0) {
                    outbox.enqueue(
                            "ProductsBatchImported",
                            "product.batch-imported",
                            "PRODUCT",
                            "BATCH",
                            completedAt.toEpochMilli(),
                            Map.of(
                                    "jobId", job.jobId(),
                                    "succeededRows", res.succeededRows()
                            )
                    );
                }
                return Boolean.TRUE;
            });
            linked = Boolean.TRUE.equals(won);
            if (!linked) {
                throw new LostJobOwnershipException("Worker mất quyền sở hữu trước khi công bố báo cáo import " + job.jobId());
            }
        } finally {
            if (!linked) {
                cleanupUnlinkedCandidateObject(job.jobId(), candidateReportKey);
            }
        }
    }

    private void runReportExportJob(
            BackgroundJob job,
            String claimToken,
            AtomicBoolean ownershipLost
    ) {
        checkOwnershipNotLost(job.jobId(), ownershipLost);
        String reportType = job.parametersJson() == null ? "REVENUE" : job.parametersJson().trim().toUpperCase(Locale.ROOT);
        String csv = switch (reportType) {
            case "REVENUE" -> reportReadPort.buildRevenueReportCsv();
            case "ORDERS" -> reportReadPort.buildOrdersReportCsv(5000);
            case "INVENTORY" -> reportReadPort.buildInventoryReportCsv();
            case "TOP_PRODUCTS" -> reportReadPort.buildTopProductsReportCsv(200);
            default -> throw new PermanentJobValidationException("Loại báo cáo không hợp lệ: " + reportType);
        };
        checkOwnershipNotLost(job.jobId(), ownershipLost);

        byte[] csvBytes = csv.getBytes(StandardCharsets.UTF_8);
        String candidateResultKey = "reports/" + job.jobId()
                + "/attempt-" + shortAttemptTag(claimToken, job.attemptCount())
                + "-" + reportType.toLowerCase(Locale.ROOT) + ".csv";
        storage.putObject(verifiedBucket, candidateResultKey, "text/csv", csvBytes);

        boolean linked = false;
        try {
            Instant completedAt = Instant.now(clock);
            Boolean won = transactions.execute(() -> {
                boolean updated = jobStore.markSucceeded(
                        job.jobId(), claimToken, 1, 1, 1, 0, candidateResultKey, completedAt
                );
                if (!updated) {
                    return Boolean.FALSE;
                }
                notifications.notifyUser(
                        job.ownerUserId(),
                        "REPORT_READY",
                        "Báo cáo " + reportType + " đã sẵn sàng tải xuống",
                        "Báo cáo " + reportType + " (#" + shortJobId(job.jobId()) + ") đã được xuất lên Object Storage.",
                        "JOB",
                        job.jobId(),
                        job.jobId(),
                        "JOB-DONE"
                );
                return Boolean.TRUE;
            });
            linked = Boolean.TRUE.equals(won);
            if (!linked) {
                throw new LostJobOwnershipException("Worker mất quyền sở hữu trước khi công bố file báo cáo " + job.jobId());
            }
        } finally {
            if (!linked) {
                cleanupUnlinkedCandidateObject(job.jobId(), candidateResultKey);
            }
        }
    }

    private void runInvoiceJob(
            BackgroundJob job,
            String claimToken,
            AtomicBoolean ownershipLost
    ) {
        checkOwnershipNotLost(job.jobId(), ownershipLost);
        Long orderId = Long.parseLong(job.parametersJson().trim());
        String invoiceText = reportReadPort.buildOrderInvoiceText(orderId);
        checkOwnershipNotLost(job.jobId(), ownershipLost);

        String candidateResultKey = "invoices/order-" + orderId + "/"
                + job.jobId() + "-attempt-" + shortAttemptTag(claimToken, job.attemptCount()) + ".txt";
        storage.putObject(
                verifiedBucket,
                candidateResultKey,
                "text/plain;charset=UTF-8",
                invoiceText.getBytes(StandardCharsets.UTF_8)
        );

        boolean linked = false;
        try {
            Instant completedAt = Instant.now(clock);
            Boolean won = transactions.execute(() ->
                    jobStore.markSucceeded(job.jobId(), claimToken, 1, 1, 1, 0, candidateResultKey, completedAt)
            );
            linked = Boolean.TRUE.equals(won);
            if (!linked) {
                throw new LostJobOwnershipException("Worker mất quyền sở hữu trước khi công bố hóa đơn " + job.jobId());
            }
        } finally {
            if (!linked) {
                cleanupUnlinkedCandidateObject(job.jobId(), candidateResultKey);
            }
        }
    }

    private void runHighPriorityNotificationJob(
            BackgroundJob job,
            String claimToken,
            AtomicBoolean ownershipLost
    ) {
        checkOwnershipNotLost(job.jobId(), ownershipLost);
        String text = (job.parametersJson() == null || job.parametersJson().isBlank())
                ? "Thông báo hệ thống khẩn"
                : job.parametersJson();
        Instant completedAt = Instant.now(clock);
        Boolean won = transactions.execute(() -> {
            boolean updated = jobStore.markSucceeded(job.jobId(), claimToken, 1, 1, 1, 0, null, completedAt);
            if (!updated) {
                return Boolean.FALSE;
            }
            notifications.notifyUser(
                    job.ownerUserId(),
                    "PRIORITY_ALERT",
                    "Cảnh báo ưu tiên cao",
                    text,
                    "JOB",
                    job.jobId(),
                    job.jobId(),
                    "JOB-HIGH"
            );
            return Boolean.TRUE;
        });
        if (!Boolean.TRUE.equals(won)) {
            throw new LostJobOwnershipException("Worker mất quyền sở hữu khi xử lý thông báo ưu tiên cao " + job.jobId());
        }
    }

    private void cleanupUnlinkedCandidateObject(String jobId, String candidateKey) {
        try {
            String activeKey = jobStore.findById(jobId)
                    .map(BackgroundJob::resultObjectKey)
                    .orElse(null);
            if (!candidateKey.equals(activeKey)) {
                storage.deleteObjectIfExists(verifiedBucket, candidateKey);
            }
        } catch (RuntimeException ignored) {
            // Best-effort orphan candidate cleanup; active result key is never touched
        }
    }

    private static void checkOwnershipNotLost(String jobId, AtomicBoolean ownershipLost) {
        if (ownershipLost != null && ownershipLost.get()) {
            throw new LostJobOwnershipException("Worker đã mất lease trong quá trình xử lý job " + jobId);
        }
    }

    private static boolean isPermanentValidationError(Exception ex) {
        if (ex instanceof PermanentJobValidationException) {
            return true;
        }
        if (ex instanceof IllegalArgumentException iae) {
            String m = iae.getMessage();
            return m != null && (m.contains("Header CSV") || m.contains("vượt giới hạn") || m.contains("Checksum"));
        }
        return false;
    }

    private static JobWorkQueuePort.JobClaimCheckMessage toClaimCheckMessage(BackgroundJob job) {
        return new JobWorkQueuePort.JobClaimCheckMessage(
                job.jobId(),
                job.jobType(),
                job.priority(),
                job.inputObjectKey(),
                job.ownerUserId(),
                job.inputChecksum()
        );
    }

    private static String shortAttemptTag(String claimToken, int attemptCount) {
        String clean = claimToken == null ? "0" : claimToken.replaceAll("[^A-Za-z0-9]", "");
        String tail = clean.length() > 12 ? clean.substring(clean.length() - 12) : clean;
        return attemptCount + "-" + tail;
    }

    private static String shortJobId(String jobId) {
        if (jobId == null) {
            return "unknown";
        }
        return jobId.length() > 8 ? jobId.substring(0, 8) : jobId;
    }

    private void enforceAdmissionBackpressure(JobPriority priority) {
        long active = jobStore.countActiveJobs();
        int activeLimit = priority == JobPriority.HIGH ? (int) Math.ceil(maxActiveJobs * 1.25) : maxActiveJobs;
        if (active >= activeLimit) {
            throw new QueueBackpressureException(
                    "Hàng đợi tác vụ nền đã đạt giới hạn an toàn (" + active + "/" + activeLimit + "). Vui lòng thử lại sau.",
                    10
            );
        }
        if (workQueue.isBrokerEnabled() && outbox != null) {
            long pendingOutbox = outbox.countPendingOrProcessing();
            int outboxLimit = priority == JobPriority.HIGH ? (int) Math.ceil(maxOutboxBacklog * 1.25) : maxOutboxBacklog;
            if (pendingOutbox >= outboxLimit) {
                throw new QueueBackpressureException(
                        "Hàng đợi Outbox điều phối tác vụ đã đạt ngưỡng an toàn (" + pendingOutbox + "/" + outboxLimit + "). Vui lòng thử lại sau.",
                        10
                );
            }
        }
    }

    private JobDetailView toJobDetailView(BackgroundJob job) {
        String downloadUrl = null;
        if (job.status() == BackgroundJobStatus.SUCCEEDED
                && job.resultObjectKey() != null
                && !job.resultObjectKey().isBlank()) {
            downloadUrl = storage.presignDownload(verifiedBucket, job.resultObjectKey(), downloadTtl);
        }
        return new JobDetailView(
                job.jobId(),
                job.jobType().name(),
                job.priority().name(),
                job.ownerUserId(),
                job.status().name(),
                job.policy(),
                job.parametersJson(),
                job.totalItems(),
                job.processedItems(),
                job.succeededItems(),
                job.failedItems(),
                job.errorSummary(),
                job.resultObjectKey(),
                downloadUrl,
                job.workerId(),
                job.attemptCount(),
                job.createdAt(),
                job.startedAt(),
                job.completedAt()
        );
    }

    private User requireActiveAdmin(String email) {
        if (email == null || email.isBlank()) {
            throw new ForbiddenOperationException("Yêu cầu đăng nhập");
        }
        User user = users.findByEmail(email.toLowerCase(Locale.ROOT))
                .filter(u -> u.status() == UserStatus.ACTIVE)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy quản trị viên đang hoạt động"));
        if (user.role() != Role.ADMIN) {
            throw new ForbiddenOperationException("Chỉ ADMIN được phép thực hiện tác vụ nền quản trị");
        }
        return user;
    }

    private static byte[] readBoundedBytes(InputStream in, long maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        long total = 0;
        int r;
        while ((r = in.read(buf)) != -1) {
            total += r;
            if (total > maxBytes) {
                throw new PermanentJobValidationException("Tệp CSV trên Object Storage vượt giới hạn " + maxBytes + " bytes");
            }
            out.write(buf, 0, r);
        }
        return out.toByteArray();
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 calculation failed", ex);
        }
    }

    private static final class PermanentJobValidationException extends IllegalArgumentException {
        PermanentJobValidationException(String message) {
            super(message);
        }
    }

    public record CsvUploadIntent(
            String uploadId,
            String objectKey,
            String uploadUrl,
            int expiresInSeconds,
            Map<String, String> requiredHeaders
    ) {}

    public record AcceptedJob(
            String jobId,
            String status,
            String statusUrl
    ) {}

    public record JobDetailView(
            String jobId,
            String jobType,
            String priority,
            Long ownerUserId,
            String status,
            String policy,
            String parameters,
            int totalItems,
            int processedItems,
            int succeededItems,
            int failedItems,
            String errorSummary,
            String resultObjectKey,
            String downloadUrl,
            String workerId,
            int attemptCount,
            Instant createdAt,
            Instant startedAt,
            Instant completedAt
    ) {}

    public record JobPage(
            List<JobDetailView> items,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {}

    public record RowErrorPage(
            List<ImportRowError> items,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {}

    public record JobQueueTelemetryView(
            boolean workerBrokerEnabled,
            int activeWorkers,
            long activeJobsInDb,
            Long oldestQueuedJobAgeMs,
            Map<String, Long> queueDepths,
            Map<String, Long> dlqDepths,
            long jobsCompletedCount,
            long jobsFailedCount
    ) {}
}
