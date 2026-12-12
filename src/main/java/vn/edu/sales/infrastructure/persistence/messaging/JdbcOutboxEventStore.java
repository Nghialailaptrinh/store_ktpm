package vn.edu.sales.infrastructure.persistence.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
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
        Instant now = Instant.now();
        String correlationId = MDC.get(RequestCorrelationFilter.MDC_KEY);
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = UUID.randomUUID().toString();
        }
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

    /**
     * Short lease-claim transaction: reclaims expired PROCESSING leases, claims up to {@code batchSize}
     * due PENDING events atomically via optimistic CAS (`WHERE event_id = ? AND status = 'PENDING'`),
     * and commits immediately so NO database connection is held open during RabbitMQ network I/O.
     */
    @Transactional
    public List<OutboxEventRecord> claimBatchForPublishing(
            String publisherId,
            int batchSize,
            Duration leaseDuration
    ) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Instant now = Instant.now();
            Timestamp nowTs = Timestamp.from(now);
            Timestamp leaseExpiresTs = Timestamp.from(now.plus(leaseDuration));

            jdbc.update("""
                    UPDATE outbox_events
                    SET status = 'PENDING',
                        claimed_by = NULL,
                        claim_expires_at = NULL
                    WHERE status = 'PROCESSING' AND claim_expires_at < ?
                    """, nowTs);

            List<String> candidates = jdbc.queryForList("""
                    SELECT event_id
                    FROM outbox_events
                    WHERE status = 'PENDING' AND next_attempt_at <= ?
                    ORDER BY created_at ASC
                    LIMIT ?
                    """, String.class, nowTs, Math.max(1, batchSize));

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
                        WHERE event_id = ? AND status = 'PENDING'
                        """, publisherId, leaseExpiresTs, eventId);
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
    public void markPublished(String eventId, Instant publishedAt) {
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            jdbc.update("""
                    UPDATE outbox_events
                    SET status = 'PUBLISHED',
                        published_at = ?,
                        claimed_by = NULL,
                        claim_expires_at = NULL,
                        last_error = NULL
                    WHERE event_id = ?
                    """, Timestamp.from(publishedAt), eventId);
            return null;
        });
    }

    @Transactional
    public void markPublishFailure(
            String eventId,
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
                    WHERE event_id = ?
                    """,
                    targetStatus,
                    Timestamp.from(nextAttemptAt),
                    safeErr,
                    eventId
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
