package vn.edu.sales.infrastructure.persistence.job;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.domain.exception.LostJobOwnershipException;
import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.BackgroundJobStatus;
import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.ImportRowError;
import vn.edu.sales.domain.model.JobPriority;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcBackgroundJobStore implements BackgroundJobStore {
    private static final RowMapper<BackgroundJob> JOB_MAPPER = JdbcBackgroundJobStore::mapJob;
    private static final RowMapper<ImportRowError> ERR_MAPPER = JdbcBackgroundJobStore::mapRowError;
    private static final Duration DEFAULT_LEASE_DURATION = Duration.ofSeconds(30);

    private final JdbcTemplate jdbc;

    public JdbcBackgroundJobStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(BackgroundJob job) {
        Instant created = job.createdAt() != null ? job.createdAt() : Instant.now();
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            jdbc.update("""
                    INSERT INTO background_jobs (
                        job_id, job_type, priority, owner_user_id, status, policy,
                        input_object_key, input_checksum, parameters_json,
                        total_items, processed_items, succeeded_items, failed_items,
                        error_summary, result_object_key, worker_id,
                        claim_token, lease_expires_at, last_heartbeat_at,
                        attempt_count, max_attempts, next_attempt_at,
                        created_at, started_at, completed_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    job.jobId(),
                    job.jobType().name(),
                    job.priority().name(),
                    job.ownerUserId(),
                    job.status().name(),
                    job.policy(),
                    job.inputObjectKey(),
                    job.inputChecksum(),
                    job.parametersJson(),
                    job.totalItems(),
                    job.processedItems(),
                    job.succeededItems(),
                    job.failedItems(),
                    job.errorSummary(),
                    job.resultObjectKey(),
                    job.workerId(),
                    job.claimToken(),
                    toTimestamp(job.leaseExpiresAt()),
                    toTimestamp(job.lastHeartbeatAt()),
                    job.attemptCount(),
                    job.maxAttempts(),
                    toTimestamp(job.nextAttemptAt()),
                    Timestamp.from(created),
                    toTimestamp(job.startedAt()),
                    toTimestamp(job.completedAt())
            );
            return null;
        });
    }

    @Override
    public Optional<BackgroundJob> findById(String jobId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.query("SELECT * FROM background_jobs WHERE job_id = ?", JOB_MAPPER, jobId)
                        .stream().findFirst()
        );
    }

    @Override
    public List<BackgroundJob> findRecent(int page, int size) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.query("""
                        SELECT * FROM background_jobs
                        ORDER BY created_at DESC
                        LIMIT ? OFFSET ?
                        """, JOB_MAPPER, size, page * size)
        );
    }

    @Override
    public long countAll() {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long cnt = jdbc.queryForObject("SELECT COUNT(*) FROM background_jobs", Long.class);
            return cnt == null ? 0L : cnt;
        });
    }

    @Override
    public long countActiveJobs() {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long cnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM background_jobs WHERE status IN ('QUEUED', 'RUNNING')",
                    Long.class
            );
            return cnt == null ? 0L : cnt;
        });
    }

    @Override
    public Optional<Instant> findOldestQueuedCreatedAt() {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Timestamp ts = jdbc.queryForObject(
                    "SELECT MIN(created_at) FROM background_jobs WHERE status = 'QUEUED'",
                    Timestamp.class
            );
            return ts != null ? Optional.of(ts.toInstant()) : Optional.empty();
        });
    }

    @Override
    public ClaimAttemptResult tryClaimForExecution(
            String jobId,
            String workerId,
            Instant now,
            Duration leaseDuration
    ) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            List<BackgroundJob> rows = jdbc.query(
                    "SELECT * FROM background_jobs WHERE job_id = ? FOR UPDATE",
                    JOB_MAPPER,
                    jobId
            );
            if (rows.isEmpty()) {
                return new ClaimAttemptResult(ClaimStatus.NOT_FOUND, null, null);
            }
            BackgroundJob current = rows.get(0);
            BackgroundJobStatus currentStatus = current.status();

            if (currentStatus == BackgroundJobStatus.SUCCEEDED || currentStatus == BackgroundJobStatus.CANCELLED) {
                return new ClaimAttemptResult(ClaimStatus.ALREADY_TERMINAL, null, current);
            }

            if (currentStatus == BackgroundJobStatus.RUNNING) {
                if (current.leaseExpiresAt() != null && current.leaseExpiresAt().isAfter(now)) {
                    return new ClaimAttemptResult(ClaimStatus.ACTIVE_LEASE_HELD, null, current);
                }
                if (current.attemptCount() >= current.maxAttempts()) {
                    String summary = current.errorSummary() != null && !current.errorSummary().isBlank()
                            ? current.errorSummary()
                            : "Job vượt quá giới hạn retry (" + current.maxAttempts() + ") sau khi hết hạn lease";
                    jdbc.update("""
                            UPDATE background_jobs
                            SET status = 'FAILED',
                                claim_token = NULL,
                                lease_expires_at = NULL,
                                next_attempt_at = NULL,
                                error_summary = ?,
                                completed_at = COALESCE(completed_at, ?)
                            WHERE job_id = ? AND status = 'RUNNING'
                            """,
                            truncateError(summary),
                            Timestamp.from(now),
                            jobId
                    );
                    BackgroundJob exhausted = findByIdInternal(jobId).orElse(current);
                    return new ClaimAttemptResult(ClaimStatus.MAX_ATTEMPTS_EXHAUSTED, null, exhausted);
                }
            } else if (currentStatus == BackgroundJobStatus.FAILED) {
                if (current.nextAttemptAt() == null || current.attemptCount() >= current.maxAttempts()) {
                    return new ClaimAttemptResult(ClaimStatus.ALREADY_TERMINAL, null, current);
                }
                if (current.nextAttemptAt().isAfter(now)) {
                    return new ClaimAttemptResult(ClaimStatus.RETRY_NOT_DUE, null, current);
                }
            } else if (currentStatus == BackgroundJobStatus.QUEUED) {
                if (current.nextAttemptAt() != null && current.nextAttemptAt().isAfter(now)) {
                    return new ClaimAttemptResult(ClaimStatus.RETRY_NOT_DUE, null, current);
                }
                if (current.attemptCount() >= current.maxAttempts()) {
                    String summary = current.errorSummary() != null && !current.errorSummary().isBlank()
                            ? current.errorSummary()
                            : "Job vượt quá giới hạn retry (" + current.maxAttempts() + ")";
                    jdbc.update("""
                            UPDATE background_jobs
                            SET status = 'FAILED',
                                claim_token = NULL,
                                lease_expires_at = NULL,
                                next_attempt_at = NULL,
                                error_summary = ?,
                                completed_at = COALESCE(completed_at, ?)
                            WHERE job_id = ? AND status = 'QUEUED'
                            """,
                            truncateError(summary),
                            Timestamp.from(now),
                            jobId
                    );
                    BackgroundJob exhausted = findByIdInternal(jobId).orElse(current);
                    return new ClaimAttemptResult(ClaimStatus.MAX_ATTEMPTS_EXHAUSTED, null, exhausted);
                }
            }

            Duration effectiveLease = (leaseDuration != null && !leaseDuration.isZero() && !leaseDuration.isNegative())
                    ? leaseDuration
                    : DEFAULT_LEASE_DURATION;
            String safeWorker = (workerId == null || workerId.isBlank()) ? "worker" : workerId.trim();
            String tokenPrefix = safeWorker.length() > 48 ? safeWorker.substring(0, 48) : safeWorker;
            String claimToken = tokenPrefix + ":" + UUID.randomUUID();
            String storedWorkerId = safeWorker.length() > 80 ? safeWorker.substring(0, 80) : safeWorker;
            Instant leaseExpiresAt = now.plus(effectiveLease);

            int updated = jdbc.update("""
                    UPDATE background_jobs
                    SET status = 'RUNNING',
                        worker_id = ?,
                        claim_token = ?,
                        lease_expires_at = ?,
                        last_heartbeat_at = ?,
                        attempt_count = attempt_count + 1,
                        next_attempt_at = NULL,
                        started_at = COALESCE(started_at, ?)
                    WHERE job_id = ?
                      AND status = ?
                    """,
                    storedWorkerId,
                    claimToken,
                    Timestamp.from(leaseExpiresAt),
                    Timestamp.from(now),
                    Timestamp.from(now),
                    jobId,
                    currentStatus.name()
            );
            if (updated != 1) {
                BackgroundJob latest = findByIdInternal(jobId).orElse(current);
                return new ClaimAttemptResult(ClaimStatus.ACTIVE_LEASE_HELD, null, latest);
            }
            BackgroundJob claimed = findByIdInternal(jobId).orElseThrow();
            return new ClaimAttemptResult(ClaimStatus.CLAIMED, claimToken, claimed);
        });
    }

    @Override
    public void verifyActiveClaimForUpdate(String jobId, String claimToken) {
        if (claimToken == null || claimToken.isBlank()) {
            throw new LostJobOwnershipException("Thiếu claimToken khi ghi dữ liệu cho job " + jobId);
        }
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            List<ClaimRow> rows = jdbc.query(
                    "SELECT status, claim_token FROM background_jobs WHERE job_id = ? FOR UPDATE",
                    (rs, rowNum) -> new ClaimRow(rs.getString("status"), rs.getString("claim_token")),
                    jobId
            );
            if (rows.isEmpty()) {
                throw new LostJobOwnershipException("Không tìm thấy job đang thực thi: " + jobId);
            }
            ClaimRow row = rows.get(0);
            if (!BackgroundJobStatus.RUNNING.name().equals(row.status())
                    || !Objects.equals(claimToken, row.claimToken())) {
                throw new LostJobOwnershipException(
                        "Worker đã mất quyền sở hữu (stale fencing token) đối với job " + jobId
                );
            }
            return null;
        });
    }

    @Override
    public boolean renewLease(
            String jobId,
            String claimToken,
            Instant heartbeatAt,
            Instant newLeaseExpiresAt
    ) {
        if (claimToken == null || claimToken.isBlank()) {
            return false;
        }
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                UPDATE background_jobs
                SET last_heartbeat_at = ?,
                    lease_expires_at = ?
                WHERE job_id = ?
                  AND status = 'RUNNING'
                  AND claim_token = ?
                """,
                Timestamp.from(heartbeatAt),
                Timestamp.from(newLeaseExpiresAt),
                jobId,
                claimToken
        ) == 1);
    }

    @Override
    public boolean updateProgress(
            String jobId,
            String claimToken,
            int totalItems,
            int processedItems,
            int succeededItems,
            int failedItems,
            Instant heartbeatAt,
            Instant newLeaseExpiresAt
    ) {
        if (claimToken == null || claimToken.isBlank()) {
            return false;
        }
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                UPDATE background_jobs
                SET total_items = ?,
                    processed_items = ?,
                    succeeded_items = ?,
                    failed_items = ?,
                    last_heartbeat_at = ?,
                    lease_expires_at = ?
                WHERE job_id = ?
                  AND status = 'RUNNING'
                  AND claim_token = ?
                """,
                totalItems,
                processedItems,
                succeededItems,
                failedItems,
                Timestamp.from(heartbeatAt),
                Timestamp.from(newLeaseExpiresAt),
                jobId,
                claimToken
        ) == 1);
    }

    @Override
    public boolean markSucceeded(
            String jobId,
            String claimToken,
            int totalItems,
            int processedItems,
            int succeededItems,
            int failedItems,
            String resultObjectKey,
            Instant completedAt
    ) {
        if (claimToken == null || claimToken.isBlank()) {
            return false;
        }
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                UPDATE background_jobs
                SET status = 'SUCCEEDED',
                    total_items = ?,
                    processed_items = ?,
                    succeeded_items = ?,
                    failed_items = ?,
                    result_object_key = ?,
                    error_summary = NULL,
                    claim_token = NULL,
                    lease_expires_at = NULL,
                    next_attempt_at = NULL,
                    completed_at = ?
                WHERE job_id = ?
                  AND status = 'RUNNING'
                  AND claim_token = ?
                """,
                totalItems,
                processedItems,
                succeededItems,
                failedItems,
                resultObjectKey,
                Timestamp.from(completedAt),
                jobId,
                claimToken
        ) == 1);
    }

    @Override
    public boolean releaseForRetry(
            String jobId,
            String claimToken,
            String errorSummary,
            Instant nextAttemptAt
    ) {
        if (claimToken == null || claimToken.isBlank()) {
            return false;
        }
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                UPDATE background_jobs
                SET status = 'QUEUED',
                    error_summary = ?,
                    claim_token = NULL,
                    lease_expires_at = NULL,
                    next_attempt_at = ?
                WHERE job_id = ?
                  AND status = 'RUNNING'
                  AND claim_token = ?
                """,
                truncateError(errorSummary),
                Timestamp.from(nextAttemptAt),
                jobId,
                claimToken
        ) == 1);
    }

    @Override
    public boolean markFailed(
            String jobId,
            String claimToken,
            String errorSummary,
            Instant completedAt
    ) {
        if (claimToken == null || claimToken.isBlank()) {
            return false;
        }
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                UPDATE background_jobs
                SET status = 'FAILED',
                    error_summary = ?,
                    claim_token = NULL,
                    lease_expires_at = NULL,
                    next_attempt_at = NULL,
                    completed_at = ?
                WHERE job_id = ?
                  AND status = 'RUNNING'
                  AND claim_token = ?
                """,
                truncateError(errorSummary),
                Timestamp.from(completedAt),
                jobId,
                claimToken
        ) == 1);
    }

    @Override
    public boolean tryCancelQueued(String jobId, Instant completedAt) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                UPDATE background_jobs
                SET status = 'CANCELLED',
                    claim_token = NULL,
                    lease_expires_at = NULL,
                    next_attempt_at = NULL,
                    completed_at = ?
                WHERE job_id = ? AND status = 'QUEUED'
                """, Timestamp.from(completedAt), jobId) == 1);
    }

    @Override
    public boolean failQueuedDispatchExhausted(String jobId, String errorSummary, Instant completedAt) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                UPDATE background_jobs
                SET status = 'FAILED',
                    claim_token = NULL,
                    lease_expires_at = NULL,
                    next_attempt_at = NULL,
                    error_summary = ?,
                    completed_at = COALESCE(completed_at, ?)
                WHERE job_id = ? AND status = 'QUEUED'
                """, truncateError(errorSummary), Timestamp.from(completedAt), jobId) == 1);
    }

    @Override
    public List<BackgroundJob> findExpiredRunningJobsForUpdate(Instant now, int limit) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.query("""
                        SELECT * FROM background_jobs
                        WHERE status = 'RUNNING'
                          AND (lease_expires_at IS NULL OR lease_expires_at <= ?)
                        ORDER BY lease_expires_at ASC, created_at ASC
                        LIMIT ? FOR UPDATE SKIP LOCKED
                        """,
                        JOB_MAPPER,
                        Timestamp.from(now),
                        Math.max(1, limit)
                )
        );
    }

    @Override
    public List<BackgroundJob> claimDueRetries(Instant now, int limit) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            List<BackgroundJob> due = jdbc.query("""
                    SELECT * FROM background_jobs
                    WHERE status = 'QUEUED' AND lease_expires_at IS NULL
                      AND next_attempt_at <= ? AND attempt_count > 0
                    ORDER BY next_attempt_at, job_id
                    LIMIT ? FOR UPDATE SKIP LOCKED
                    """, JOB_MAPPER, Timestamp.from(now), limit);
            for (BackgroundJob job : due) {
                jdbc.update("UPDATE background_jobs SET next_attempt_at = NULL WHERE job_id = ?", job.jobId());
            }
            return due;
        });
    }

    @Override
    public boolean recoverExpiredRunningJobToQueued(
            String jobId,
            String expectedClaimToken,
            String errorSummary,
            Instant now
    ) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                UPDATE background_jobs
                SET status = 'QUEUED',
                    claim_token = NULL,
                    lease_expires_at = NULL,
                    next_attempt_at = NULL,
                    error_summary = ?
                WHERE job_id = ?
                  AND status = 'RUNNING'
                  AND ((? IS NULL AND claim_token IS NULL) OR claim_token = ?)
                  AND (lease_expires_at IS NULL OR lease_expires_at <= ?)
                """,
                truncateError(errorSummary),
                jobId,
                expectedClaimToken,
                expectedClaimToken,
                Timestamp.from(now)
        ) == 1);
    }

    @Override
    public boolean failExpiredRunningJobExhausted(
            String jobId,
            String expectedClaimToken,
            String errorSummary,
            Instant completedAt
    ) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                UPDATE background_jobs
                SET status = 'FAILED',
                    claim_token = NULL,
                    lease_expires_at = NULL,
                    next_attempt_at = NULL,
                    error_summary = ?,
                    completed_at = COALESCE(completed_at, ?)
                WHERE job_id = ?
                  AND status = 'RUNNING'
                  AND ((? IS NULL AND claim_token IS NULL) OR claim_token = ?)
                  AND (lease_expires_at IS NULL OR lease_expires_at <= ?)
                """,
                truncateError(errorSummary),
                Timestamp.from(completedAt),
                jobId,
                expectedClaimToken,
                expectedClaimToken,
                Timestamp.from(completedAt)
        ) == 1);
    }

    @Override
    public void replaceRowErrorsInLineRange(
            String jobId,
            int minLineInclusive,
            int maxLineInclusive,
            List<ImportRowError> errors
    ) {
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            jdbc.update(
                    "DELETE FROM import_job_row_errors WHERE job_id = ? AND line_number >= ? AND line_number <= ?",
                    jobId,
                    minLineInclusive,
                    maxLineInclusive
            );
            insertRowErrorsBatch(errors);
            return null;
        });
    }

    @Override
    public void deleteRowErrorsAfterLine(String jobId, int maxLineInclusive) {
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            jdbc.update(
                    "DELETE FROM import_job_row_errors WHERE job_id = ? AND line_number > ?",
                    jobId,
                    maxLineInclusive
            );
            return null;
        });
    }

    @Override
    public void deleteRowErrorsByJobId(String jobId) {
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            jdbc.update("DELETE FROM import_job_row_errors WHERE job_id = ?", jobId);
            return null;
        });
    }

    @Override
    public void insertRowErrorsBatch(List<ImportRowError> errors) {
        if (errors == null || errors.isEmpty()) {
            return;
        }
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            jdbc.batchUpdate("""
                    INSERT INTO import_job_row_errors (
                        job_id, line_number, raw_sku, error_code, error_message, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    errors,
                    errors.size(),
                    (PreparedStatement ps, ImportRowError e) -> {
                        ps.setString(1, e.jobId());
                        ps.setInt(2, e.lineNumber());
                        ps.setString(3, e.rawSku());
                        ps.setString(4, e.errorCode());
                        String msg = e.errorMessage() != null && e.errorMessage().length() > 290
                                ? e.errorMessage().substring(0, 290)
                                : e.errorMessage();
                        ps.setString(5, msg);
                        ps.setTimestamp(6, Timestamp.from(e.createdAt() != null ? e.createdAt() : Instant.now()));
                    }
            );
            return null;
        });
    }

    @Override
    public List<ImportRowError> findRowErrors(String jobId, int page, int size) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.query("""
                        SELECT * FROM import_job_row_errors
                        WHERE job_id = ?
                        ORDER BY line_number ASC, id ASC
                        LIMIT ? OFFSET ?
                        """, ERR_MAPPER, jobId, size, page * size)
        );
    }

    @Override
    public long countRowErrors(String jobId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long cnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM import_job_row_errors WHERE job_id = ?",
                    Long.class,
                    jobId
            );
            return cnt == null ? 0L : cnt;
        });
    }

    private Optional<BackgroundJob> findByIdInternal(String jobId) {
        return jdbc.query("SELECT * FROM background_jobs WHERE job_id = ?", JOB_MAPPER, jobId)
                .stream().findFirst();
    }

    private static Timestamp toTimestamp(Instant instant) {
        return instant != null ? Timestamp.from(instant) : null;
    }

    private static String truncateError(String errorSummary) {
        if (errorSummary == null || errorSummary.isBlank()) {
            return "Job execution failed";
        }
        return errorSummary.length() > 480 ? errorSummary.substring(0, 480) : errorSummary;
    }

    private static BackgroundJob mapJob(ResultSet rs, int rowNum) throws SQLException {
        Timestamp leaseExp = rs.getTimestamp("lease_expires_at");
        Timestamp hbTs = rs.getTimestamp("last_heartbeat_at");
        Timestamp nextTs = rs.getTimestamp("next_attempt_at");
        Timestamp startTs = rs.getTimestamp("started_at");
        Timestamp compTs = rs.getTimestamp("completed_at");
        return new BackgroundJob(
                rs.getString("job_id"),
                BackgroundJobType.valueOf(rs.getString("job_type")),
                JobPriority.valueOf(rs.getString("priority")),
                rs.getLong("owner_user_id"),
                BackgroundJobStatus.valueOf(rs.getString("status")),
                rs.getString("policy"),
                rs.getString("input_object_key"),
                rs.getString("input_checksum"),
                rs.getString("parameters_json"),
                rs.getInt("total_items"),
                rs.getInt("processed_items"),
                rs.getInt("succeeded_items"),
                rs.getInt("failed_items"),
                rs.getString("error_summary"),
                rs.getString("result_object_key"),
                rs.getString("worker_id"),
                rs.getString("claim_token"),
                leaseExp != null ? leaseExp.toInstant() : null,
                hbTs != null ? hbTs.toInstant() : null,
                rs.getInt("attempt_count"),
                rs.getInt("max_attempts"),
                nextTs != null ? nextTs.toInstant() : null,
                rs.getTimestamp("created_at").toInstant(),
                startTs != null ? startTs.toInstant() : null,
                compTs != null ? compTs.toInstant() : null
        );
    }

    private static ImportRowError mapRowError(ResultSet rs, int rowNum) throws SQLException {
        return new ImportRowError(
                rs.getLong("id"),
                rs.getString("job_id"),
                rs.getInt("line_number"),
                rs.getString("raw_sku"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getTimestamp("created_at").toInstant()
        );
    }

    private record ClaimRow(String status, String claimToken) {}
}
