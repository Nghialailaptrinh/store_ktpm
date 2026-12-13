package vn.edu.sales.application.port.out;

import java.time.Instant;

public interface ProcessedEventStore {

    boolean isAlreadyProcessed(String consumerName, String eventId);

    /**
     * Atomically records `(consumerName, eventId)` inside the current DB transaction.
     *
     * @return {@code true} if this event has NOT been processed before by {@code consumerName};
     *         {@code false} if `(consumerName, eventId)` already exists (idempotent duplicate delivery).
     */
    boolean tryRecordProcessed(
            String consumerName,
            String eventId,
            String eventType,
            String aggregateId,
            long aggregateVersion,
            Instant processedAt
    );

    /**
     * Atomically compares and advances the highest applied {@code aggregateVersion} for
     * `(consumerName, aggregateType, aggregateId)`.
     *
     * @return {@code true} if {@code incomingVersion > lastAppliedVersion} (safe to mutate aggregate state);
     *         {@code false} if an equal or newer event version has already been applied (out-of-order stale event).
     */
    boolean advanceAggregateVersion(
            String consumerName,
            String aggregateType,
            String aggregateId,
            long incomingVersion,
            Instant updatedAt
    );
}
