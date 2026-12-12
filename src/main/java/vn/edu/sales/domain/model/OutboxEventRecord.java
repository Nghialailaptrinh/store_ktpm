package vn.edu.sales.domain.model;

import java.time.Instant;

public record OutboxEventRecord(
        String eventId,
        String eventType,
        String routingKey,
        int schemaVersion,
        String aggregateType,
        String aggregateId,
        long aggregateVersion,
        String correlationId,
        String payloadJson,
        OutboxStatus status,
        String claimedBy,
        Instant claimExpiresAt,
        int attemptCount,
        Instant nextAttemptAt,
        String lastError,
        Instant createdAt,
        Instant publishedAt
) {}
