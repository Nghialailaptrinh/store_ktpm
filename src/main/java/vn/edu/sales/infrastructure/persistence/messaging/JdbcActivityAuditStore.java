package vn.edu.sales.infrastructure.persistence.messaging;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import vn.edu.sales.domain.model.DomainEventEnvelope;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Repository
public class JdbcActivityAuditStore {
    private final JdbcTemplate jdbc;

    public JdbcActivityAuditStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void recordIfAbsent(DomainEventEnvelope env, String summary) {
        Integer existing = jdbc.query(
                "SELECT 1 FROM activity_audit_logs WHERE event_id = ?",
                (rs, rowNum) -> 1,
                env.eventId()
        ).stream().findFirst().orElse(null);
        if (existing != null) {
            return;
        }
        String cleanSummary = summary == null ? env.eventType() : (summary.length() > 480 ? summary.substring(0, 480) : summary);
        try {
            jdbc.update("""
                    INSERT INTO activity_audit_logs (
                        event_id, event_type, aggregate_type, aggregate_id,
                        aggregate_version, correlation_id, summary, occurred_at, recorded_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    env.eventId(),
                    env.eventType(),
                    env.aggregateType(),
                    env.aggregateId(),
                    env.aggregateVersion(),
                    env.correlationId(),
                    cleanSummary,
                    Timestamp.from(env.occurredAt()),
                    Timestamp.from(Instant.now())
            );
        } catch (DuplicateKeyException ignored) {
        }
    }

    public long countAll() {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long cnt = jdbc.queryForObject("SELECT COUNT(*) FROM activity_audit_logs", Long.class);
            return cnt == null ? 0L : cnt;
        });
    }

    public List<AuditEntry> findByAggregate(String aggregateType, String aggregateId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.query("""
                SELECT event_id, event_type, aggregate_type, aggregate_id, aggregate_version, correlation_id, summary, occurred_at
                FROM activity_audit_logs
                WHERE aggregate_type = ? AND aggregate_id = ?
                ORDER BY recorded_at ASC, id ASC
                """,
                (rs, rowNum) -> new AuditEntry(
                        rs.getString("event_id"),
                        rs.getString("event_type"),
                        rs.getString("aggregate_type"),
                        rs.getString("aggregate_id"),
                        rs.getLong("aggregate_version"),
                        rs.getString("correlation_id"),
                        rs.getString("summary"),
                        rs.getTimestamp("occurred_at").toInstant()
                ),
                aggregateType,
                aggregateId
        ));
    }

    public record AuditEntry(
            String eventId,
            String eventType,
            String aggregateType,
            String aggregateId,
            long aggregateVersion,
            String correlationId,
            String summary,
            Instant occurredAt
    ) {}
}
