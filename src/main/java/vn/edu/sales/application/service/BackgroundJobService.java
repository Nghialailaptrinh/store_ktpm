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

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class BackgroundJobService {
    private static final Set<String> VALID_REPORT_TYPES = Set.of("REVENUE", "ORDERS", "INVENTORY", "TOP_PRODUCTS");

    private final BackgroundJobStore jobStore;
    private final JobWorkQueuePort workQueue;
    private final ObjectStoragePort storage;
    private final ProductImportBatchPort importBatchPort;
    private final ReportDataReadPort reportReadPort;
    private final NotificationService notifications;
    private final UserRepository users;
    private final TransactionRunner transactions;
    private final ProductReadCache productCache;
    private final String stagingBucket;
    private final String verifiedBucket;
    private final Duration uploadTtl;
    private final Duration downloadTtl;
    private final long maxCsvBytes;
    private final int maxActiveJobs;
    private final int importBatchSize;
    private final Clock clock;
    private volatile DomainEventOutboxPort outbox;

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
                stagingBucket,
                verifiedBucket,
                uploadTtl,
                downloadTtl,
                maxCsvBytes,
                maxActiveJobs,
                importBatchSize,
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
        this.jobStore = jobStore;
        this.workQueue = workQueue;
        this.storage = storage;
        this.importBatchPort = importBatchPort;
        this.reportReadPort = reportReadPort;
        this.notifications = notifications;
        this.users = users;
        this.transactions = transactions;
        this.productCache = productCache;
        this.stagingBucket = stagingBucket;
        this.verifiedBucket = verifiedBucket;
        this.uploadTtl = uploadTtl;
        this.downloadTtl = downloadTtl;
        this.maxCsvBytes = maxCsvBytes;
        this.maxActiveJobs = Math.max(1, maxActiveJobs);
        this.importBatchSize = Math.max(1, importBatchSize);
        this.clock = clock;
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
        enforceAdmissionBackpressure(JobPriority.NORMAL);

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

        JobPriority priority = requestedPriority != null ? requestedPriority : JobPriority.NORMAL;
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
                0,
                now,
                null,
                null
        );

        String finalChecksum = checksum;
        transactions.execute(() -> {
            jobStore.insert(job);
            return null;
        });

        workQueue.enqueueClaimCheck(new JobWorkQueuePort.JobClaimCheckMessage(
                jobId,
                BackgroundJobType.IMPORT_PRODUCTS,
                priority,
                claimObjectKey,
                admin.id(),
                finalChecksum
        ));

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
                0,
                now,
                null,
                null
        );
        transactions.execute(() -> {
            jobStore.insert(job);
            return null;
        });

        workQueue.enqueueClaimCheck(new JobWorkQueuePort.JobClaimCheckMessage(
                jobId,
                BackgroundJobType.EXPORT_SALES_REPORT,
                priority,
                null,
                admin.id(),
                null
        ));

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
                0,
                now,
                null,
                null
        );
        transactions.execute(() -> {
            jobStore.insert(job);
            return null;
        });

        workQueue.enqueueClaimCheck(new JobWorkQueuePort.JobClaimCheckMessage(
                jobId,
                jobType,
                effectivePriority,
                null,
                admin.id(),
                null
        ));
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
                null, null, null, 0,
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

    /**
     * Worker execution entry point invoked by Competing Consumers (`RabbitJobWorkerCoordinator`)
     * or isolated synchronous benchmark paths (`BM-P3-03`, `BM-P3-06`).
     */
    public void executeClaimedJob(
            JobWorkQueuePort.JobClaimCheckMessage claim,
            String workerId,
            boolean rowByRowImportBenchmarkMode
    ) {
        Instant startedAt = Instant.now(clock);
        boolean claimed = transactions.execute(() -> jobStore.tryClaimForExecution(claim.jobId(), workerId, startedAt));
        if (!claimed) {
            // Already SUCCEEDED or CANCELLED -> idempotent no-op!
            return;
        }

        BackgroundJob job = jobStore.findById(claim.jobId())
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy job: " + claim.jobId()));

        try {
            switch (job.jobType()) {
                case IMPORT_PRODUCTS -> runImportJob(job, claim, rowByRowImportBenchmarkMode);
                case EXPORT_SALES_REPORT -> runReportExportJob(job);
                case GENERATE_ORDER_INVOICE -> runInvoiceJob(job);
                case SEND_NOTIFICATION -> runHighPriorityNotificationJob(job);
                case PROCESS_PRODUCT_IMAGE -> throw new IllegalArgumentException("Unsupported standalone image job");
            }
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            transactions.execute(() -> {
                jobStore.markFailed(job.jobId(), msg, Instant.now(clock));
                return null;
            });
            throw (ex instanceof RuntimeException re) ? re : new IllegalStateException(msg, ex);
        }
    }

    public void setOutbox(DomainEventOutboxPort outbox) {
        this.outbox = outbox;
    }

    private void runImportJob(
            BackgroundJob job,
            JobWorkQueuePort.JobClaimCheckMessage claim,
            boolean rowByRowMode
    ) throws Exception {
        String key = claim.objectKey() != null ? claim.objectKey() : job.inputObjectKey();
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Import job thiếu Claim Check objectKey");
        }

        // Verify SHA-256 checksum if provided before running pipeline
        String expectedSha = claim.checksum() != null ? claim.checksum() : job.inputChecksum();
        byte[] allBytes;
        try (InputStream checkStream = storage.openObjectStream(stagingBucket, key)) {
            allBytes = readBoundedBytes(checkStream, maxCsvBytes);
        }
        if (expectedSha != null && !expectedSha.isBlank()) {
            String actualSha = sha256Hex(allBytes);
            if (!expectedSha.equalsIgnoreCase(actualSha)) {
                throw new IllegalArgumentException("Checksum SHA-256 tệp CSV không khớp trên Object Storage");
            }
        }

        // Clear any leftover row errors from a prior aborted worker attempt so retry diagnostics stay exact
        jobStore.deleteRowErrorsByJobId(job.jobId());

        ProductImportPipeline pipeline = new ProductImportPipeline(
                importBatchPort, jobStore, productCache, importBatchSize
        );
        ProductImportPipeline.PipelineExecutionResult res;
        try (InputStream stream = new ByteArrayInputStream(allBytes)) {
            res = pipeline.execute(job.jobId(), job.ownerUserId(), stream, rowByRowMode);
        }

        String reportKey = "imports/results/" + job.jobId() + "-report.csv";
        storage.putObject(verifiedBucket, reportKey, "text/csv", res.reportCsv().getBytes(StandardCharsets.UTF_8));

        Instant completedAt = Instant.now(clock);
        transactions.execute(() -> {
            jobStore.markSucceeded(
                    job.jobId(),
                    res.totalRows(),
                    res.totalRows(),
                    res.succeededRows(),
                    res.failedRows(),
                    reportKey,
                    completedAt
            );
            notifications.notifyUser(
                    job.ownerUserId(),
                    "IMPORT_COMPLETED",
                    "Import CSV hoàn tất (" + res.succeededRows() + "/" + res.totalRows() + " thành công)",
                    "Tác vụ import #" + job.jobId().substring(0, 8) + ": "
                            + res.succeededRows() + " sản phẩm thành công, " + res.failedRows() + " dòng lỗi.",
                    "JOB",
                    job.jobId(),
                    job.jobId(),
                    "JOB-DONE"
            );
            DomainEventOutboxPort sink = this.outbox;
            if (sink != null && res.succeededRows() > 0) {
                sink.enqueue(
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
            return null;
        });
    }

    private void runReportExportJob(BackgroundJob job) {
        String reportType = job.parametersJson() == null ? "REVENUE" : job.parametersJson().trim().toUpperCase(Locale.ROOT);
        String csv = switch (reportType) {
            case "REVENUE" -> reportReadPort.buildRevenueReportCsv();
            case "ORDERS" -> reportReadPort.buildOrdersReportCsv(5000);
            case "INVENTORY" -> reportReadPort.buildInventoryReportCsv();
            case "TOP_PRODUCTS" -> reportReadPort.buildTopProductsReportCsv(200);
            default -> throw new IllegalArgumentException("Loại báo cáo không hợp lệ: " + reportType);
        };
        byte[] csvBytes = csv.getBytes(StandardCharsets.UTF_8);
        String resultKey = "reports/" + job.jobId() + "-" + reportType.toLowerCase(Locale.ROOT) + ".csv";
        storage.putObject(verifiedBucket, resultKey, "text/csv", csvBytes);

        Instant completedAt = Instant.now(clock);
        transactions.execute(() -> {
            jobStore.markSucceeded(job.jobId(), 1, 1, 1, 0, resultKey, completedAt);
            notifications.notifyUser(
                    job.ownerUserId(),
                    "REPORT_READY",
                    "Báo cáo " + reportType + " đã sẵn sàng tải xuống",
                    "Báo cáo " + reportType + " (#" + job.jobId().substring(0, 8) + ") đã được xuất lên Object Storage.",
                    "JOB",
                    job.jobId(),
                    job.jobId(),
                    "JOB-DONE"
            );
            return null;
        });
    }

    private void runInvoiceJob(BackgroundJob job) {
        Long orderId = Long.parseLong(job.parametersJson().trim());
        String invoiceText = reportReadPort.buildOrderInvoiceText(orderId);
        String resultKey = "invoices/order-" + orderId + "-" + job.jobId() + ".txt";
        storage.putObject(verifiedBucket, resultKey, "text/plain;charset=UTF-8",
                invoiceText.getBytes(StandardCharsets.UTF_8));
        Instant completedAt = Instant.now(clock);
        transactions.execute(() -> {
            jobStore.markSucceeded(job.jobId(), 1, 1, 1, 0, resultKey, completedAt);
            return null;
        });
    }

    private void runHighPriorityNotificationJob(BackgroundJob job) {
        String text = (job.parametersJson() == null || job.parametersJson().isBlank())
                ? "Thông báo hệ thống khẩn"
                : job.parametersJson();
        Instant completedAt = Instant.now(clock);
        transactions.execute(() -> {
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
            jobStore.markSucceeded(job.jobId(), 1, 1, 1, 0, null, completedAt);
            return null;
        });
    }

    private void enforceAdmissionBackpressure(JobPriority priority) {
        long active = jobStore.countActiveJobs();
        // HIGH priority jobs get an extra 25% emergency headroom over LOW/NORMAL admission cap
        int limit = priority == JobPriority.HIGH ? (int) Math.ceil(maxActiveJobs * 1.25) : maxActiveJobs;
        if (active >= limit) {
            throw new QueueBackpressureException(
                    "Hàng đợi tác vụ nền đã đạt giới hạn an toàn (" + active + "/" + limit + "). Vui lòng thử lại sau.",
                    10
            );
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
                throw new IllegalArgumentException("Tệp CSV trên Object Storage vượt giới hạn " + maxBytes + " bytes");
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

    public record CsvUploadIntent(
            String uploadId,
            String objectKey,
            String uploadUrl,
            int expiresInSeconds,
            java.util.Map<String, String> requiredHeaders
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
            java.util.Map<String, Long> queueDepths,
            java.util.Map<String, Long> dlqDepths,
            long jobsCompletedCount,
            long jobsFailedCount
    ) {}
}
