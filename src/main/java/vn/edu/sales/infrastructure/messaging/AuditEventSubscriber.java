package vn.edu.sales.infrastructure.messaging;

import vn.edu.sales.domain.model.DomainEventEnvelope;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcActivityAuditStore;

/**
 * Independent Audit subscriber (`store.audit` bound to `#` on `store.events`).
 * Demonstrates Publisher-Subscriber decoupling: receives all Order, Product, and Inventory events
 * without any dependency from OrderService/ProductService onto Audit logic.
 */
public class AuditEventSubscriber implements TransactionalEventSubscriber {
    private final JdbcActivityAuditStore auditStore;

    public AuditEventSubscriber(JdbcActivityAuditStore auditStore) {
        this.auditStore = auditStore;
    }

    @Override
    public void processInTransaction(DomainEventEnvelope env) {
        String summary = env.eventType() + " on " + env.aggregateType() + "#" + env.aggregateId()
                + " (v" + env.aggregateVersion() + ")";
        auditStore.recordIfAbsent(env, summary);
    }
}
