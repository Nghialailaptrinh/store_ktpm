package vn.edu.sales.infrastructure.messaging;

import vn.edu.sales.domain.model.DomainEventEnvelope;

@FunctionalInterface
public interface TransactionalEventSubscriber {
    void processInTransaction(DomainEventEnvelope envelope);
}
