package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.JobPriority;

import java.util.Map;

public interface JobWorkQueuePort {

    void enqueueClaimCheck(JobClaimCheckMessage claim);

    default boolean isBrokerEnabled() {
        return false;
    }

    default String resolveTargetQueue(JobPriority priority) {
        return switch (priority != null ? priority : JobPriority.NORMAL) {
            case HIGH -> "store.jobs.high";
            case NORMAL -> "store.jobs.normal";
            case LOW -> "store.jobs.low";
        };
    }

    default void tryTriggerImmediateDispatch() {
    }

    QueueTelemetrySnapshot queueTelemetry();

    record JobClaimCheckMessage(
            String jobId,
            BackgroundJobType jobType,
            JobPriority priority,
            String objectKey,
            Long ownerId,
            String checksum
    ) {}

    record QueueTelemetrySnapshot(
            boolean workerBrokerEnabled,
            int activeWorkers,
            Map<String, Long> queueDepths,
            Map<String, Long> dlqDepths,
            long jobsCompletedCount,
            long jobsFailedCount
    ) {}
}
