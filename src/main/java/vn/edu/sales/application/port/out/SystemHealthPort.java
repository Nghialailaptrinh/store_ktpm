package vn.edu.sales.application.port.out;

import java.util.Map;

public interface SystemHealthPort {

    LivenessReport checkLiveness();

    ReadinessReport checkReadiness();

    record LivenessReport(
            String service,
            String status,
            String processRole,
            String instanceId,
            long uptimeSeconds
    ) {}

    record ReadinessReport(
            String service,
            String status,
            boolean ready,
            String processRole,
            String instanceId,
            Map<String, String> dependencies
    ) {}
}
