package vn.edu.sales.application.port.out;

import java.util.Map;

public interface DomainEventOutboxPort {

    String enqueue(
            String eventType,
            String routingKey,
            String aggregateType,
            String aggregateId,
            long aggregateVersion,
            Map<String, Object> payload
    );
}
