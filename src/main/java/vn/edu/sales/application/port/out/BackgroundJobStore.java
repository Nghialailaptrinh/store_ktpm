package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.ImportRowError;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface BackgroundJobStore {

    enum ClaimStatus {
        CLAIMED,
        ACTIVE_LEASE_HELD,
        RETRY_NOT_DUE,
        ALREADY_TERMINAL,
        MAX_ATTEMPTS_EXHAUSTED,
        NOT_FOUND
    }

    record ClaimAttemptResult(
            ClaimStatus status,
            String claimToken,
            BackgroundJob job
    ) {
        public boolean isClaimed() {
            return status == ClaimStatus.CLAIMED && claimToken != null && !claimToken.isBlank();
        }
    }

    void insert(BackgroundJob job);

    Optional<BackgroundJob> findById(String jobId);

    List<BackgroundJob> findRecent(int page, int size);

    long countAll();

    long countActiveJobs();

    Optional<Instant> findOldestQueuedCreatedAt();

    /**
     * Atomically claims execution ownership of a job using a leased fencing token.
     * <ul>
     *   <li>{@code QUEUED} (with {@code next_attempt_at == null || next_attempt_at <= now}): claimed if {@code attempt_count < max_attempts}.</li>
     *   <li>{@code RUNNING} with active lease ({@code lease_expires_at > now}): rejected ({@code ACTIVE_LEASE_HELD}).</li>
     *   <li>{@code RUNNING} with expired lease ({@code lease_expires_at <= now}): reclaimed if {@code attempt_count < max_attempts},
     *       otherwise transitioned to terminal {@code FAILED} ({@code MAX_ATTEMPTS_EXHAUSTED}).</li>
     *   <li>{@code FAILED}: claimed only when explicitly scheduled for retry ({@code next_attempt_at != null && next_attempt_at <= now && attempt_count < max_attempts}).</li>
     *   <li>{@code SUCCEEDED} / {@code CANCELLED}: rejected ({@code ALREADY_TERMINAL}).</li>
     * </ul>
     */
    ClaimAttemptResult tryClaimForExecution(
            String jobId,
            String workerId,
            Instant now,
            Duration leaseDuration
    );

    /**
     * Locks the job row inside an active write transaction and throws {@code LostJobOwnershipException}
     * if the job is no longer {@code RUNNING} under {@code claimToken}.
     */
    void verifyActiveClaimForUpdate(String jobId, String claimToken);

    boolean renewLease(
            String jobId,
            String claimToken,
            Instant heartbeatAt,
            Instant newLeaseExpiresAt
    );

    boolean updateProgress(
            String jobId,
            String claimToken,
            int totalItems,
            int processedItems,
            int succeededItems,
            int failedItems,
            Instant heartbeatAt,
            Instant newLeaseExpiresAt
    );

    boolean markSucceeded(
            String jobId,
            String claimToken,
            int totalItems,
            int processedItems,
            int succeededItems,
            int failedItems,
            String resultObjectKey,
            Instant completedAt
    );

    boolean releaseForRetry(
            String jobId,
            String claimToken,
            String errorSummary,
            Instant nextAttemptAt
    );

    boolean markFailed(
            String jobId,
            String claimToken,
            String errorSummary,
            Instant completedAt
    );

    boolean tryCancelQueued(String jobId, Instant completedAt);

    boolean failQueuedDispatchExhausted(String jobId, String errorSummary, Instant completedAt);

    /**
     * Finds {@code RUNNING} jobs whose lease has expired at or before {@code now} so an independent
     * recovery sweeper can either transition exhausted jobs to {@code FAILED} or re-queue/re-dispatch them.
     */
    List<BackgroundJob> findExpiredRunningJobsForUpdate(Instant now, int limit);

    /** Consume due retry markers in the same transaction that persists dispatch intents. */
    List<BackgroundJob> claimDueRetries(Instant now, int limit);

    boolean recoverExpiredRunningJobToQueued(
            String jobId,
            String expectedClaimToken,
            String errorSummary,
            Instant now
    );

    boolean failExpiredRunningJobExhausted(
            String jobId,
            String expectedClaimToken,
            String errorSummary,
            Instant completedAt
    );

    void replaceRowErrorsInLineRange(String jobId, int minLineInclusive, int maxLineInclusive, List<ImportRowError> errors);

    void deleteRowErrorsAfterLine(String jobId, int maxLineInclusive);

    void deleteRowErrorsByJobId(String jobId);

    void insertRowErrorsBatch(List<ImportRowError> errors);

    List<ImportRowError> findRowErrors(String jobId, int page, int size);

    long countRowErrors(String jobId);
}
