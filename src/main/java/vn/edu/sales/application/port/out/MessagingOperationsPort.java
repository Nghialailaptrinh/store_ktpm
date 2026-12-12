package vn.edu.sales.application.port.out;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public interface MessagingOperationsPort {

    MessagingTelemetrySnapshot snapshot();

    int triggerOutboxPublishNow();

    List<DlqMessageView> inspectDlq(String dlqName, int limit);

    RedriveResult redriveDlq(String dlqName, int maxMessages);

    record MessagingTelemetrySnapshot(
            boolean brokerEnabled,
            Boolean brokerReachable,
            long outboxPending,
            long outboxPublished,
            long outboxFailed,
            long outboxPublishSuccessCount,
            long outboxPublishFailureCount,
            long consumerProcessedCount,
            long consumerDuplicateCount,
            long consumerOutOfOrderSkippedCount,
            long consumerFailureCount,
            long dlqRoutedCount,
            Map<String, Long> queueDepths,
            Map<String, Long> dlqDepths,
            long auditLogCount
    ) {}

    record DlqMessageView(
            String queueName,
            String eventId,
            String eventType,
            String correlationId,
            int attemptCount,
            String errorReason,
            String failedAt,
            String payloadSnippet
    ) {}

    record RedriveResult(
            String sourceDlq,
            String targetQueue,
            int redrivenCount,
            Instant executedAt
    ) {}
}
