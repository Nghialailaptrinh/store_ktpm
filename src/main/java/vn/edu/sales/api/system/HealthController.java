package vn.edu.sales.api.system;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;

import java.util.Locale;

/** Process readiness and non-breaking runtime telemetry headers for load benchmarking. */
@RestController
public class HealthController {
    private final ProductReadCache productCache;
    private final RuntimeTelemetryPort telemetry;

    public HealthController() {
        this(null, null);
    }

    @Autowired
    public HealthController(
            @Autowired(required = false) ProductReadCache productCache,
            @Autowired(required = false) RuntimeTelemetryPort telemetry
    ) {
        this.productCache = productCache;
        this.telemetry = telemetry;
    }

    @GetMapping("/api/health")
    public ResponseEntity<HealthResponse> health() {
        HttpHeaders headers = new HttpHeaders();
        if (productCache != null) {
            ProductReadCache.CacheStats stats = productCache.stats();
            headers.set("X-Cache-Hits", String.valueOf(stats.hitCount()));
            headers.set("X-Cache-Misses", String.valueOf(stats.missCount()));
            headers.set("X-Cache-Evictions", String.valueOf(stats.evictionCount()));
            headers.set("X-Cache-Hit-Rate", String.format(Locale.ROOT, "%.4f", stats.hitRate()));
        }
        if (telemetry != null) {
            RuntimeTelemetryPort.Snapshot snap = telemetry.snapshot();
            headers.set("X-Sql-Queries", String.valueOf(snap.sqlQueryCount()));
            headers.set("X-Sql-Time-Us", String.valueOf(snap.sqlTotalTimeMicros()));
            headers.set("X-Pool-Active", String.valueOf(snap.poolActive()));
            headers.set("X-Pool-Idle", String.valueOf(snap.poolIdle()));
            headers.set("X-Pool-Total", String.valueOf(snap.poolTotal()));
            headers.set("X-Pool-Waiting", String.valueOf(snap.poolWaiting()));
        }
        return ResponseEntity.ok()
                .headers(headers)
                .body(new HealthResponse("single-store-service", "UP", "base"));
    }

    public record HealthResponse(String service, String status, String stage) {}
}
