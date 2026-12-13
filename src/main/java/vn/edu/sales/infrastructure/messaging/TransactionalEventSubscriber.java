package vn.edu.sales.infrastructure.messaging;

import vn.edu.sales.domain.model.DomainEventEnvelope;

public interface TransactionalEventSubscriber {
    void processInTransaction(DomainEventEnvelope envelope);

    default boolean requiresExternalCompletionBeforeProcessedMark(DomainEventEnvelope envelope) {
        return false;
    }

    default void afterCommitOutsideTransaction(DomainEventEnvelope envelope) {
    }
}
