package vn.edu.sales.api.system;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.port.out.EmailGatewayPort;
import vn.edu.sales.application.port.out.ResilienceTelemetryPort;
import vn.edu.sales.application.port.out.ThrottlingTelemetryPort;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Isolated benchmark-only control & outbound email probe endpoint for:
 *   - BM-P3-07 (`R0 / R1 / R2 / R3` Resilience comparison)
 *   - BM-P3-08 (`Shared` vs `Isolated Bulkhead` comparison)
 *   - BM-P3-09 (`Direct` vs `Outbound Ambassador` proxy comparison)
 *   - BM-P3-10 (`Unthrottled` vs `Outbound Rate-Limited` 20 req/s email dispatch)
 *   - BM-P3-11 (`Throttling OFF` vs `Load-Aware Hysteresis Throttling ON` overload protection)
 * Registered ONLY when `app.integration.benchmark-control-enabled=true` (disabled in production).
 */
@RestController
@RequestMapping("/api/admin/benchmark-resilience")
@ConditionalOnProperty(name = "app.integration.benchmark-control-enabled", havingValue = "true")
public class BenchmarkResilienceControlEndpoint {
    private final ResilienceTelemetryPort resilience;
    private final EmailGatewayPort emailGateway;
    private final ThrottlingTelemetryPort throttling;

    @Autowired
    public BenchmarkResilienceControlEndpoint(
            ResilienceTelemetryPort resilience,
            EmailGatewayPort emailGateway,
            @Autowired(required = false) ThrottlingTelemetryPort throttling
    ) {
        this.resilience = resilience;
        this.emailGateway = emailGateway;
        this.throttling = throttling;
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        return buildStatePayload();
    }

    @PostMapping("/configure")
    public Map<String, Object> configure(@RequestBody ConfigureResilienceRequest request) {
        resilience.reconfigureForBenchmark(
                request.resilienceMode(),
                request.bulkheadIsolated(),
                request.outboundEmailRateLimitEnabled(),
                Boolean.TRUE.equals(request.resetMetrics())
        );
        if (request.outboundBaseUrl() != null || request.outboundProviderApiKey() != null) {
            resilience.reconfigureOutboundTargetForBenchmark(
                    request.outboundBaseUrl(),
                    request.outboundProviderApiKey()
            );
        }
        if (throttling != null && (request.throttlingEnabled() != null
                || request.highActiveRequests() != null
                || request.lowActiveRequests() != null
                || request.highDbWaiting() != null
                || request.lowDbWaiting() != null
                || Boolean.TRUE.equals(request.resetThrottlingMetrics()))) {
            throttling.reconfigureForBenchmark(
                    request.throttlingEnabled(),
                    request.highActiveRequests(),
                    request.lowActiveRequests(),
                    request.highDbWaiting(),
                    request.lowDbWaiting(),
                    Boolean.TRUE.equals(request.resetThrottlingMetrics())
            );
        }
        return buildStatePayload();
    }

    private Map<String, Object> buildStatePayload() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resilienceMode", resilience.resilienceMode());
        out.put("outboundEmailRateLimitEnabled", resilience.isOutboundEmailRateLimitEnabled());
        out.put("outboundBaseUrl", resilience.outboundBaseUrl());
        out.put("outboundHasProviderApiKey", resilience.outboundHasProviderApiKey());
        out.put("snapshots", resilience.snapshots());
        out.put("throttling", throttling != null ? throttling.snapshot() : null);
        return out;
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
            Boolean resetMetrics,
            String outboundBaseUrl,
            String outboundProviderApiKey,
            Boolean throttlingEnabled,
            Integer highActiveRequests,
            Integer lowActiveRequests,
            Integer highDbWaiting,
            Integer lowDbWaiting,
            Boolean resetThrottlingMetrics
    ) {}

    public record EmailProbeRequest(
            String recipientEmail,
            String subject,
            String body,
            String idempotencyKey
    ) {}
}
