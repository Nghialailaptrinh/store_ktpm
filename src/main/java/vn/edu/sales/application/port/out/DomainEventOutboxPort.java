package vn.edu.sales.application.port.out;

import java.util.Map;

@FunctionalInterface
public interface DomainEventOutboxPort {

    String AVG_BACKGROUND_JOB_AGGREGATE_TYPE = "BACKGROUND_JOB";
    String JOB_DISPATCH_EVENT_TYPE = "JobDispatchRequested";

    String enqueue(
            String eventType,
            String routingKey,
            String aggregateType,
            String aggregateId,
            long aggregateVersion,
            Map<String, Object> payload
    );

    default String enqueueJobDispatch(
            JobWorkQueuePort.JobClaimCheckMessage claim,
            String targetRoutingQueue
    ) {
        throw new UnsupportedOperationException("Durable job dispatch requires a transactional outbox store");
    }

    default long countPendingOrProcessing() {
        return 0L;
    }
}
