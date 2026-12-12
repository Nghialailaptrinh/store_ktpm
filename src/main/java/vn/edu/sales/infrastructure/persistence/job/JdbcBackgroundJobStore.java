package vn.edu.sales.infrastructure.persistence.job;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.BackgroundJobStore;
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
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class JdbcBackgroundJobStore implements BackgroundJobStore {
    private static final RowMapper<BackgroundJob> JOB_MAPPER = JdbcBackgroundJobStore::mapJob;
    private static final RowMapper<ImportRowError> ERR_MAPPER = JdbcBackgroundJobStore::mapRowError;

    private final JdbcTemplate jdbc;

    public JdbcBackgroundJobStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(BackgroundJob job) {
        Instant created = job.createdAt() != null ? job.createdAt() : Instant.now();
        jdbc.update("""
                INSERT INTO background_jobs (
                    job_id, job_type, priority, owner_user_id, status, policy,
                    input_object_key, input_checksum, parameters_json,
                    total_items, processed_items, succeeded_items, failed_items,
                    error_summary, result_object_key, worker_id, attempt_count,
                    created_at, started_at, completed_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
                job.attemptCount(),
                Timestamp.from(created),
                job.startedAt() != null ? Timestamp.from(job.startedAt()) : null,
                job.completedAt() != null ? Timestamp.from(job.completedAt()) : null
        );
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
    public boolean tryClaimForExecution(String jobId, String workerId, Instant startedAt) {
        List<String> rows = jdbc.query(
                "SELECT status FROM background_jobs WHERE job_id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getString("status"),
                jobId
        );
        if (rows.isEmpty()) {
            return false;
        }
        BackgroundJobStatus current = BackgroundJobStatus.valueOf(rows.get(0));
        if (current == BackgroundJobStatus.SUCCEEDED || current == BackgroundJobStatus.CANCELLED) {
            return false;
        }
        int updated = jdbc.update("""
                UPDATE background_jobs
                SET status = 'RUNNING',
                    worker_id = ?,
                    attempt_count = attempt_count + 1,
                    started_at = COALESCE(started_at, ?)
                WHERE job_id = ?
                """,
                workerId,
                Timestamp.from(startedAt),
                jobId
        );
        return updated == 1;
    }

    @Override
    public void updateProgress(String jobId, int totalItems, int processedItems, int succeededItems, int failedItems) {
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            jdbc.update("""
                    UPDATE background_jobs
                    SET total_items = ?,
                        processed_items = ?,
                        succeeded_items = ?,
                        failed_items = ?
                    WHERE job_id = ?
                    """, totalItems, processedItems, succeededItems, failedItems, jobId);
            return null;
        });
    }

    @Override
    public void markSucceeded(
            String jobId,
            int totalItems,
            int processedItems,
            int succeededItems,
            int failedItems,
            String resultObjectKey,
            Instant completedAt
    ) {
        jdbc.update("""
                UPDATE background_jobs
                SET status = 'SUCCEEDED',
                    total_items = ?,
                    processed_items = ?,
                    succeeded_items = ?,
                    failed_items = ?,
                    result_object_key = ?,
                    error_summary = NULL,
                    completed_at = ?
                WHERE job_id = ?
                """,
                totalItems,
                processedItems,
                succeededItems,
                failedItems,
                resultObjectKey,
                Timestamp.from(completedAt),
                jobId
        );
    }

    @Override
    public void markFailed(String jobId, String errorSummary, Instant completedAt) {
        String safe = errorSummary == null
                ? "Job execution failed"
                : (errorSummary.length() > 480 ? errorSummary.substring(0, 480) : errorSummary);
        jdbc.update("""
                UPDATE background_jobs
                SET status = 'FAILED',
                    error_summary = ?,
                    completed_at = ?
                WHERE job_id = ? AND status NOT IN ('SUCCEEDED', 'CANCELLED')
                """, safe, Timestamp.from(completedAt), jobId);
    }

    @Override
    public boolean tryCancelQueued(String jobId, Instant completedAt) {
        int updated = jdbc.update("""
                UPDATE background_jobs
                SET status = 'CANCELLED',
                    completed_at = ?
                WHERE job_id = ? AND status = 'QUEUED'
                """, Timestamp.from(completedAt), jobId);
        return updated == 1;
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

    private static BackgroundJob mapJob(ResultSet rs, int rowNum) throws SQLException {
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
                rs.getInt("attempt_count"),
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
}
