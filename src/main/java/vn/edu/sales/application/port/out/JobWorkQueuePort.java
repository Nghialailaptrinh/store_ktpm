package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.JobPriority;

import java.util.Map;

public interface JobWorkQueuePort {

    void enqueueClaimCheck(JobClaimCheckMessage claim);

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
