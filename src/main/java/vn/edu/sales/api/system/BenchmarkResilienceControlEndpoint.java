package vn.edu.sales.api.system;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.port.out.EmailGatewayPort;
import vn.edu.sales.application.port.out.ResilienceTelemetryPort;

import java.util.Map;

/**
 * Isolated benchmark-only control & outbound email probe endpoint for:
 *   - BM-P3-07 (`R0 / R1 / R2 / R3` Resilience comparison)
 *   - BM-P3-08 (`Shared` vs `Isolated Bulkhead` comparison)
 *   - BM-P3-10 (`Unthrottled` vs `Outbound Rate-Limited` 20 req/s email dispatch)
 * Registered ONLY when `app.integration.benchmark-control-enabled=true` (disabled in production).
 */
@RestController
@RequestMapping("/api/admin/benchmark-resilience")
@ConditionalOnProperty(name = "app.integration.benchmark-control-enabled", havingValue = "true")
public class BenchmarkResilienceControlEndpoint {
    private final ResilienceTelemetryPort resilience;
    private final EmailGatewayPort emailGateway;

    public BenchmarkResilienceControlEndpoint(
            ResilienceTelemetryPort resilience,
            EmailGatewayPort emailGateway
    ) {
        this.resilience = resilience;
        this.emailGateway = emailGateway;
    }

    @PostMapping("/configure")
    public Map<String, Object> configure(@RequestBody ConfigureResilienceRequest request) {
        resilience.reconfigureForBenchmark(
                request.resilienceMode(),
                request.bulkheadIsolated(),
                request.outboundEmailRateLimitEnabled(),
                Boolean.TRUE.equals(request.resetMetrics())
        );
        return Map.of(
                "resilienceMode", resilience.resilienceMode(),
                "outboundEmailRateLimitEnabled", resilience.isOutboundEmailRateLimitEnabled(),
                "snapshots", resilience.snapshots()
        );
    }

    @PostMapping("/send-email")
    public EmailGatewayPort.EmailDispatchReceipt dispatchEmail(@RequestBody EmailProbeRequest request) {
        return emailGateway.sendTransactionalEmail(
                request.recipientEmail(),
                request.subject(),
                request.body(),
                request.idempotencyKey()
        );
    }

    public record ConfigureResilienceRequest(
            String resilienceMode,
            Boolean bulkheadIsolated,
            Boolean outboundEmailRateLimitEnabled,
            Boolean resetMetrics
    ) {}

    public record EmailProbeRequest(
            String recipientEmail,
            String subject,
            String body,
            String idempotencyKey
    ) {}
}
