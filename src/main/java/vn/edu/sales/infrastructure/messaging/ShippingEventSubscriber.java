package vn.edu.sales.infrastructure.messaging;

import vn.edu.sales.application.port.out.ProcessedEventStore;
import vn.edu.sales.domain.model.DomainEventEnvelope;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shipping subscriber (`store.shipping`) enforcing monotonic `aggregateVersion` ordering so
 * a delayed `OrderCreated(v=1)` arriving after `OrderCancelled(v=5)` never schedules shipping
 * for a cancelled order.
 */
public class ShippingEventSubscriber implements TransactionalEventSubscriber {
    private final ProcessedEventStore processedEvents;
    private final AtomicLong outOfOrderSkippedCounter;
    private final ConcurrentHashMap<String, String> observedShipmentStates = new ConcurrentHashMap<>();
    private volatile TransactionalEventSubscriber shippingDelegate;

    public ShippingEventSubscriber(
            ProcessedEventStore processedEvents,
            AtomicLong outOfOrderSkippedCounter
    ) {
        this.processedEvents = processedEvents;
        this.outOfOrderSkippedCounter = outOfOrderSkippedCounter;
    }

    public void setShippingDelegate(TransactionalEventSubscriber shippingDelegate) {
        this.shippingDelegate = shippingDelegate;
    }

    @Override
    public void processInTransaction(DomainEventEnvelope env) {
        boolean newer = processedEvents.advanceAggregateVersion(
                RabbitTopologyConstants.SHIPPING_QUEUE,
                env.aggregateType(),
                env.aggregateId(),
                env.aggregateVersion(),
                Instant.now()
        );
        if (!newer) {
            outOfOrderSkippedCounter.incrementAndGet();
            return;
        }
        String state = switch (env.eventType()) {
            case "OrderCreated" -> "READY_FOR_DISPATCH";
            case "OrderCancelled" -> "CANCELLED";
            case "ShipmentStatusChanged" -> String.valueOf(env.payload().getOrDefault("status", "UPDATED"));
            default -> env.eventType();
        };
        observedShipmentStates.put(env.aggregateId(), state);
        TransactionalEventSubscriber delegate = this.shippingDelegate;
        if (delegate != null) {
            delegate.processInTransaction(env);
        }
    }

    public String getObservedShipmentState(String orderId) {
        return observedShipmentStates.get(orderId);
    }
}
