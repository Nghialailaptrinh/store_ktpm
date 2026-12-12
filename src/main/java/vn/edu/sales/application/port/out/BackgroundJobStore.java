package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.BackgroundJobStatus;
import vn.edu.sales.domain.model.ImportRowError;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface BackgroundJobStore {

    void insert(BackgroundJob job);

    Optional<BackgroundJob> findById(String jobId);

    List<BackgroundJob> findRecent(int page, int size);

    long countAll();

    long countActiveJobs();

    Optional<Instant> findOldestQueuedCreatedAt();

    /**
     * Atomically transitions a job from QUEUED (or RUNNING during worker crash recovery) to RUNNING.
     *
     * @return {@code true} if this worker acquired execution rights; {@code false} if already SUCCEEDED/CANCELLED.
     */
    boolean tryClaimForExecution(String jobId, String workerId, Instant startedAt);

    void updateProgress(String jobId, int totalItems, int processedItems, int succeededItems, int failedItems);

    void markSucceeded(
            String jobId,
            int totalItems,
            int processedItems,
            int succeededItems,
            int failedItems,
            String resultObjectKey,
            Instant completedAt
    );

    void markFailed(String jobId, String errorSummary, Instant completedAt);

    boolean tryCancelQueued(String jobId, Instant completedAt);

    void deleteRowErrorsByJobId(String jobId);

    void insertRowErrorsBatch(List<ImportRowError> errors);

    List<ImportRowError> findRowErrors(String jobId, int page, int size);

    long countRowErrors(String jobId);
}
