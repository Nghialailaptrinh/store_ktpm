package vn.edu.sales.infrastructure.persistence.messaging;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.ProcessedEventStore;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Repository
public class JdbcProcessedEventStore implements ProcessedEventStore {
    private final JdbcTemplate jdbc;

    public JdbcProcessedEventStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean isAlreadyProcessed(String consumerName, String eventId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.query(
                        "SELECT 1 FROM processed_events WHERE consumer_name = ? AND event_id = ?",
                        (rs, rowNum) -> 1,
                        consumerName,
                        eventId
                ).stream().findFirst().isPresent()
        );
    }

    @Override
    public boolean tryRecordProcessed(
            String consumerName,
            String eventId,
            String eventType,
            String aggregateId,
            long aggregateVersion,
            Instant processedAt
    ) {
        Integer existing = jdbc.query(
                "SELECT 1 FROM processed_events WHERE consumer_name = ? AND event_id = ?",
                (rs, rowNum) -> 1,
                consumerName,
                eventId
        ).stream().findFirst().orElse(null);
        if (existing != null) {
            return false;
        }
        try {
            jdbc.update("""
                    INSERT INTO processed_events (
                        consumer_name, event_id, event_type, aggregate_id, aggregate_version, processed_at
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    consumerName,
                    eventId,
                    eventType,
                    aggregateId,
                    aggregateVersion,
                    Timestamp.from(processedAt)
            );
            return true;
        } catch (DuplicateKeyException dup) {
            return false;
        }
    }

    @Override
    public boolean advanceAggregateVersion(
            String consumerName,
            String aggregateType,
            String aggregateId,
            long incomingVersion,
            Instant updatedAt
    ) {
        List<Long> rows = jdbc.query("""
                SELECT last_version
                FROM consumer_aggregate_versions
                WHERE consumer_name = ? AND aggregate_type = ? AND aggregate_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> rs.getLong("last_version"),
                consumerName,
                aggregateType,
                aggregateId
        );
        if (rows.isEmpty()) {
            try {
                jdbc.update("""
                        INSERT INTO consumer_aggregate_versions (
                            consumer_name, aggregate_type, aggregate_id, last_version, updated_at
                        ) VALUES (?, ?, ?, ?, ?)
                        """,
                        consumerName,
                        aggregateType,
                        aggregateId,
                        incomingVersion,
                        Timestamp.from(updatedAt)
                );
                return true;
            } catch (DuplicateKeyException race) {
                int updated = jdbc.update("""
                        UPDATE consumer_aggregate_versions
                        SET last_version = ?, updated_at = ?
                        WHERE consumer_name = ? AND aggregate_type = ? AND aggregate_id = ? AND last_version < ?
                        """,
                        incomingVersion,
                        Timestamp.from(updatedAt),
                        consumerName,
                        aggregateType,
                        aggregateId,
                        incomingVersion
                );
                return updated == 1;
            }
        }

        long currentVersion = rows.get(0);
        if (incomingVersion <= currentVersion) {
            return false;
        }
        int updated = jdbc.update("""
                UPDATE consumer_aggregate_versions
                SET last_version = ?, updated_at = ?
                WHERE consumer_name = ? AND aggregate_type = ? AND aggregate_id = ? AND last_version < ?
                """,
                incomingVersion,
                Timestamp.from(updatedAt),
                consumerName,
                aggregateType,
                aggregateId,
                incomingVersion
        );
        return updated == 1;
    }

    public Long findLastVersion(String consumerName, String aggregateType, String aggregateId) {
        return jdbc.query("""
                SELECT last_version
                FROM consumer_aggregate_versions
                WHERE consumer_name = ? AND aggregate_type = ? AND aggregate_id = ?
                """,
                (rs, rowNum) -> rs.getLong("last_version"),
                consumerName,
                aggregateType,
                aggregateId
        ).stream().findFirst().orElse(null);
    }
}
