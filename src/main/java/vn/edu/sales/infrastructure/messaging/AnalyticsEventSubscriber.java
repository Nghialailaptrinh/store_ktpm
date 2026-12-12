package vn.edu.sales.infrastructure.messaging;

import vn.edu.sales.application.port.out.ProcessedEventStore;
import vn.edu.sales.domain.model.DomainEventEnvelope;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Analytics subscriber (`store.analytics`) enforcing monotonic `aggregateVersion` checks so
 * out-of-order stale events (e.g. `OrderCreated(v=1)` arriving after `OrderCancelled(v=5)`)
 * NEVER overwrite newer aggregate state. Extended in Phase 3.12 (Batch 7) to maintain CQRS projections.
 */
public class AnalyticsEventSubscriber implements TransactionalEventSubscriber {
    private final ProcessedEventStore processedEvents;
    private final AtomicLong outOfOrderSkippedCounter;
    private final ConcurrentHashMap<String, String> latestOrderStatusByAggregate = new ConcurrentHashMap<>();
    private volatile TransactionalEventSubscriber projectionDelegate;

    public AnalyticsEventSubscriber(
            ProcessedEventStore processedEvents,
            AtomicLong outOfOrderSkippedCounter
    ) {
        this.processedEvents = processedEvents;
        this.outOfOrderSkippedCounter = outOfOrderSkippedCounter;
    }

    public void setProjectionDelegate(TransactionalEventSubscriber projectionDelegate) {
        this.projectionDelegate = projectionDelegate;
    }

    @Override
    public void processInTransaction(DomainEventEnvelope env) {
        boolean newerVersion = processedEvents.advanceAggregateVersion(
                RabbitTopologyConstants.ANALYTICS_QUEUE,
                env.aggregateType(),
                env.aggregateId(),
                env.aggregateVersion(),
                Instant.now()
        );
        if (!newerVersion) {
            outOfOrderSkippedCounter.incrementAndGet();
            return;
        }
        Map<String, Object> payload = env.payload();
        Object statusObj = payload.get("status");
        if ("ORDER".equalsIgnoreCase(env.aggregateType()) && statusObj != null) {
            latestOrderStatusByAggregate.put(env.aggregateId(), String.valueOf(statusObj));
        }
        TransactionalEventSubscriber delegate = this.projectionDelegate;
        if (delegate != null) {
            delegate.processInTransaction(env);
        }
    }

    public String getObservedOrderStatus(String orderId) {
        return latestOrderStatusByAggregate.get(orderId);
    }
}
