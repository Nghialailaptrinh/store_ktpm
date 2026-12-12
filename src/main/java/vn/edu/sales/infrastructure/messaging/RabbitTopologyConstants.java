package vn.edu.sales.infrastructure.messaging;

import java.util.List;
import java.util.Set;

public final class RabbitTopologyConstants {
    public static final String EVENTS_EXCHANGE = "store.events";
    public static final String DLX_EXCHANGE = "store.dlx";

    public static final String NOTIFICATION_QUEUE = "store.notification";
    public static final String ANALYTICS_QUEUE = "store.analytics";
    public static final String SHIPPING_QUEUE = "store.shipping";
    public static final String AUDIT_QUEUE = "store.audit";

    public static final String NOTIFICATION_DLQ = "store.notification.dlq";
    public static final String ANALYTICS_DLQ = "store.analytics.dlq";
    public static final String SHIPPING_DLQ = "store.shipping.dlq";
    public static final String AUDIT_DLQ = "store.audit.dlq";

    public static final List<String> MAIN_QUEUES = List.of(
            NOTIFICATION_QUEUE,
            ANALYTICS_QUEUE,
            SHIPPING_QUEUE,
            AUDIT_QUEUE
    );

    public static final List<String> DLQ_QUEUES = List.of(
            NOTIFICATION_DLQ,
            ANALYTICS_DLQ,
            SHIPPING_DLQ,
            AUDIT_DLQ
    );

    public static final Set<String> REDRIVABLE_DLQS = Set.copyOf(DLQ_QUEUES);

    private RabbitTopologyConstants() {
    }

    public static String targetMainQueueForDlq(String dlqName) {
        return switch (dlqName) {
            case NOTIFICATION_DLQ -> NOTIFICATION_QUEUE;
            case ANALYTICS_DLQ -> ANALYTICS_QUEUE;
            case SHIPPING_DLQ -> SHIPPING_QUEUE;
            case AUDIT_DLQ -> AUDIT_QUEUE;
            default -> throw new IllegalArgumentException("DLQ không hợp lệ: " + dlqName);
        };
    }
}
