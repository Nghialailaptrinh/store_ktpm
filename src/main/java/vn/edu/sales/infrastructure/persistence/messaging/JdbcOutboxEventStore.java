package vn.edu.sales.infrastructure.persistence.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.JobWorkQueuePort;
import vn.edu.sales.domain.model.DomainEventEnvelope;
import vn.edu.sales.domain.model.OutboxEventRecord;
import vn.edu.sales.domain.model.OutboxStatus;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;
import vn.edu.sales.infrastructure.security.RequestCorrelationFilter;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
public class JdbcOutboxEventStore implements DomainEventOutboxPort {
    private static final RowMapper<OutboxEventRecord> ROW_MAPPER = JdbcOutboxEventStore::mapRow;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public JdbcOutboxEventStore(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Override
    public String enqueue(
            String eventType,
            String routingKey,
            String aggregateType,
            String aggregateId,
            long aggregateVersion,
            Map<String, Object> payload
    ) {
        String eventId = UUID.randomUUID().toString();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String rawCorr = MDC.get(RequestCorrelationFilter.MDC_KEY);
        final String correlationId = (rawCorr == null || rawCorr.isBlank())
                ? UUID.randomUUID().toString()
                : rawCorr;
        DomainEventEnvelope envelope = new DomainEventEnvelope(
                eventId,
                eventType,
                1,
                aggregateType,
                aggregateId,
                aggregateVersion,
                now,
                correlationId,
                payload
        );
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize domain event envelope " + eventType, ex);
        }

        jdbc.update("""
                INSERT INTO outbox_events (
                    event_id, event_type, routing_key, schema_version,
                    aggregate_type, aggregate_id, aggregate_version, correlation_id,
                    payload, status, attempt_count, next_attempt_at, created_at
                ) VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)
                """,
                eventId,
                eventType,
                routingKey,
                aggregateType,
                aggregateId,
                aggregateVersion,
                correlationId,
                json,
                Timestamp.from(now),
                Timestamp.from(now)
        );
        return eventId;
    }

    @Override
    public String enqueueJobDispatch(
            JobWorkQueuePort.JobClaimCheckMessage claim,
            String targetRoutingQueue
    ) {
        if (claim == null || claim.jobId() == null || claim.jobId().isBlank()) {
            throw new IllegalArgumentException("JobClaimCheckMessage không hợp lệ");
        }
        if (targetRoutingQueue == null || targetRoutingQueue.isBlank()) {
            throw new IllegalArgumentException("targetRoutingQueue không được để trống");
        }
        String eventId = UUID.randomUUID().toString();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String rawCorr = MDC.get(RequestCorrelationFilter.MDC_KEY);
        final String correlationId = (rawCorr == null || rawCorr.isBlank())
                ? UUID.randomUUID().toString()
                : rawCorr;
        String json;
        try {
            json = objectMapper.writeValueAsString(claim);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize JobClaimCheckMessage for job " + claim.jobId(), ex);
        }

        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            jdbc.update("""
                    INSERT INTO outbox_events (
                        event_id, event_type, routing_key, schema_version,
                        aggregate_type, aggregate_id, aggregate_version, correlation_id,
                        payload, status, attempt_count, next_attempt_at, created_at
                    ) VALUES (?, ?, ?, 1, ?, ?, 1, ?, ?, 'PENDING', 0, ?, ?)
                    """,
                    eventId,
                    DomainEventOutboxPort.JOB_DISPATCH_EVENT_TYPE,
                    targetRoutingQueue.trim(),
                    DomainEventOutboxPort.AVG_BACKGROUND_JOB_AGGREGATE_TYPE,
                    claim.jobId(),
                    correlationId,
                    json,
                    Timestamp.from(now),
                    Timestamp.from(now)
            );
            return null;
        });
        return eventId;
    }

    /**
     * Locks only due or expired rows during claim. Broker I/O starts after commit.
     */
    @Transactional
    public List<OutboxEventRecord> claimBatchForPublishing(
            String publisherId,
            int batchSize,
            Duration leaseDuration
    ) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            String claimToken = publisherId.substring(0, Math.min(40, publisherId.length())) + ":" + UUID.randomUUID();
            Instant now = Instant.now();
            Timestamp nowTs = Timestamp.from(now);
            Timestamp leaseExpiresTs = Timestamp.from(now.plus(leaseDuration));

            List<String> candidates = jdbc.queryForList("""
                    SELECT event_id FROM outbox_events
                    WHERE (status = 'PENDING' AND next_attempt_at <= ?)
                       OR (status = 'PROCESSING' AND claim_expires_at <= ?)
                    ORDER BY created_at, event_id
                    LIMIT ? FOR UPDATE SKIP LOCKED
                    """, String.class, nowTs, nowTs, Math.max(1, batchSize));

            if (candidates.isEmpty()) {
                return List.of();
            }

            List<OutboxEventRecord> claimed = new ArrayList<>(candidates.size());
            for (String eventId : candidates) {
                int updated = jdbc.update("""
                        UPDATE outbox_events
                        SET status = 'PROCESSING',
                            claimed_by = ?,
                            claim_expires_at = ?
                        WHERE event_id = ?
                        """, claimToken, leaseExpiresTs, eventId);
                if (updated == 1) {
                    List<OutboxEventRecord> loaded = jdbc.query(
                            "SELECT * FROM outbox_events WHERE event_id = ?",
                            ROW_MAPPER,
                            eventId
                    );
                    if (!loaded.isEmpty()) {
                        claimed.add(loaded.get(0));
                    }
                }
            }
            return claimed;
        });
    }

    @Transactional
    public boolean markPublished(OutboxEventRecord record, Instant publishedAt) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.update("""
                    UPDATE outbox_events
                    SET status = 'PUBLISHED',
                        published_at = ?,
                        claimed_by = NULL,
                        claim_expires_at = NULL,
                        last_error = NULL
                    WHERE event_id = ? AND status = 'PROCESSING' AND claimed_by = ?
                    """, Timestamp.from(publishedAt), record.eventId(), record.claimedBy()) == 1);
    }

    @Transactional
    public void markPublishFailure(
            OutboxEventRecord record,
            Instant nextAttemptAt,
            String errorMessage,
            boolean markTerminalFailed
    ) {
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            String safeErr = errorMessage == null
                    ? "Unknown publish error"
                    : (errorMessage.length() > 480 ? errorMessage.substring(0, 480) : errorMessage);
            String targetStatus = markTerminalFailed ? OutboxStatus.FAILED.name() : OutboxStatus.PENDING.name();
            jdbc.update("""
                    UPDATE outbox_events
                    SET status = ?,
                        attempt_count = attempt_count + 1,
                        next_attempt_at = ?,
                        last_error = ?,
                        claimed_by = NULL,
                        claim_expires_at = NULL
                    WHERE event_id = ? AND status = 'PROCESSING' AND claimed_by = ?
                    """,
                    targetStatus,
                    Timestamp.from(nextAttemptAt),
                    safeErr,
                    record.eventId(), record.claimedBy()
            );
            return null;
        });
    }

    public long countByStatus(OutboxStatus status) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM outbox_events WHERE status = ?",
                    Long.class,
                    status.name()
            );
            return count == null ? 0L : count;
        });
    }

    @Override
    public long countPendingOrProcessing() {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM outbox_events WHERE status IN ('PENDING', 'PROCESSING')",
                    Long.class
            );
            return count == null ? 0L : count;
        });
    }

    @Transactional
    public int deletePublishedOlderThan(Instant cutoff) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.update(
                        "DELETE FROM outbox_events WHERE status = 'PUBLISHED' AND published_at < ?",
                        Timestamp.from(cutoff)
                )
        );
    }

    private static OutboxEventRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp claimExp = rs.getTimestamp("claim_expires_at");
        Timestamp pubAt = rs.getTimestamp("published_at");
        return new OutboxEventRecord(
                rs.getString("event_id"),
                rs.getString("event_type"),
                rs.getString("routing_key"),
                rs.getInt("schema_version"),
                rs.getString("aggregate_type"),
                rs.getString("aggregate_id"),
                rs.getLong("aggregate_version"),
                rs.getString("correlation_id"),
                rs.getString("payload"),
                OutboxStatus.valueOf(rs.getString("status")),
                rs.getString("claimed_by"),
                claimExp != null ? claimExp.toInstant() : null,
                rs.getInt("attempt_count"),
                rs.getTimestamp("next_attempt_at").toInstant(),
                rs.getString("last_error"),
                rs.getTimestamp("created_at").toInstant(),
                pubAt != null ? pubAt.toInstant() : null
        );
    }
}
