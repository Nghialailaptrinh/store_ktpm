package vn.edu.sales.domain.model;

import java.time.Instant;

public record BackgroundJob(
        String jobId,
        BackgroundJobType jobType,
        JobPriority priority,
        Long ownerUserId,
        BackgroundJobStatus status,
        String policy,
        String inputObjectKey,
        String inputChecksum,
        String parametersJson,
        int totalItems,
        int processedItems,
        int succeededItems,
        int failedItems,
        String errorSummary,
        String resultObjectKey,
        String workerId,
        String claimToken,
        Instant leaseExpiresAt,
        Instant lastHeartbeatAt,
        int attemptCount,
        int maxAttempts,
        Instant nextAttemptAt,
        Instant createdAt,
        Instant startedAt,
        Instant completedAt
) {
    public static final int DEFAULT_MAX_ATTEMPTS = 3;

    public BackgroundJob {
        if (jobId == null || jobId.isBlank()) throw new IllegalArgumentException("jobId không được để trống");
        if (jobType == null) throw new IllegalArgumentException("jobType không được để trống");
        if (priority == null) priority = JobPriority.NORMAL;
        if (ownerUserId == null) throw new IllegalArgumentException("ownerUserId không được để trống");
        if (status == null) status = BackgroundJobStatus.QUEUED;
        if (policy == null || policy.isBlank()) policy = "BATCH_PARTIAL_SUCCESS";
        if (maxAttempts <= 0) maxAttempts = DEFAULT_MAX_ATTEMPTS;
    }

    public BackgroundJob(
            String jobId,
            BackgroundJobType jobType,
            JobPriority priority,
            Long ownerUserId,
            BackgroundJobStatus status,
            String policy,
            String inputObjectKey,
            String inputChecksum,
            String parametersJson,
            int totalItems,
            int processedItems,
            int succeededItems,
            int failedItems,
            String errorSummary,
            String resultObjectKey,
            String workerId,
            int attemptCount,
            Instant createdAt,
            Instant startedAt,
            Instant completedAt
    ) {
        this(
                jobId,
                jobType,
                priority,
                ownerUserId,
                status,
                policy,
                inputObjectKey,
                inputChecksum,
                parametersJson,
                totalItems,
                processedItems,
                succeededItems,
                failedItems,
                errorSummary,
                resultObjectKey,
                workerId,
                null,
                null,
                null,
                attemptCount,
                DEFAULT_MAX_ATTEMPTS,
                null,
                createdAt,
                startedAt,
                completedAt
        );
    }
}
