package vn.edu.sales.domain.model;

import java.time.Instant;
import java.util.Map;

public record DomainEventEnvelope(
        String eventId,
        String eventType,
        int schemaVersion,
        String aggregateType,
        String aggregateId,
        long aggregateVersion,
        Instant occurredAt,
        String correlationId,
        Map<String, Object> payload
) {
    public DomainEventEnvelope {
        if (eventId == null || eventId.isBlank()) throw new IllegalArgumentException("eventId không được để trống");
        if (eventType == null || eventType.isBlank()) throw new IllegalArgumentException("eventType không được để trống");
        if (schemaVersion < 1) throw new IllegalArgumentException("schemaVersion phải >= 1");
        if (aggregateType == null || aggregateType.isBlank()) throw new IllegalArgumentException("aggregateType không được để trống");
        if (aggregateId == null || aggregateId.isBlank()) throw new IllegalArgumentException("aggregateId không được để trống");
        if (occurredAt == null) throw new IllegalArgumentException("occurredAt không được để trống");
        if (payload == null) payload = Map.of();
    }
}
