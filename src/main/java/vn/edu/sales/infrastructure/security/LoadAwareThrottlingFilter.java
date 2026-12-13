package vn.edu.sales.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;
import vn.edu.sales.application.port.out.ThrottlingTelemetryPort;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Load-Aware Server-Side Throttling Filter with High/Low Hysteresis (Phase 3.8 - Section XI.2–4).
 *
 * Signals monitored:
 *   1. Active in-flight HTTP requests (`inFlightRequests`)
 *   2. HikariCP Primary DB pool waiting threads (`RuntimeTelemetryPort`)
 *   3. Background Job queue backlog (sampled at most once per 500ms per instance)
 *
 * Hysteresis & Graceful Degradation:
 *   - Transitions `NORMAL -> SHEDDING` when ANY signal reaches its High threshold.
 *   - Remains in `SHEDDING` until ALL signals drop to or below their Low recovery thresholds.
 *   - While `SHEDDING`, non-essential heavy endpoints (report export, CSV import, shipping quotes,
 *     legacy imports, secondary messaging diagnostics) are shed fast with `HTTP 503` + `Retry-After: 5`
 *     so Core Catalog, Cart, Checkout, and Order History retain full thread and DB pool capacity.
 */
public class LoadAwareThrottlingFilter extends OncePerRequestFilter implements ThrottlingTelemetryPort {
    private final ObjectMapper objectMapper;
    private final RuntimeTelemetryPort runtimeTelemetry;
    private final BackgroundJobStore jobStore;

    private volatile boolean enabled;
    private volatile int highActiveRequests;
    private volatile int lowActiveRequests;
    private volatile int highDbWaiting;
    private volatile int lowDbWaiting;
    private volatile int highJobBacklog;
    private volatile int lowJobBacklog;
    private volatile int hardMaxActiveRequests;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicBoolean shedding = new AtomicBoolean(false);
    private final AtomicLong shedNonEssentialCount = new AtomicLong();
    private final AtomicLong emergencyRejectedCount = new AtomicLong();
    private final AtomicLong stateTransitionsCount = new AtomicLong();

    private volatile long cachedActiveJobs = 0L;
    private volatile long lastJobProbeAtMs = 0L;

    public LoadAwareThrottlingFilter(
            boolean enabled,
            int highActiveRequests,
            int lowActiveRequests,
            int highDbWaiting,
            int lowDbWaiting,
            int highJobBacklog,
            int lowJobBacklog,
            int hardMaxActiveRequests,
            ObjectMapper objectMapper,
            RuntimeTelemetryPort runtimeTelemetry,
            BackgroundJobStore jobStore
    ) {
        this.enabled = enabled;
        this.highActiveRequests = Math.max(2, highActiveRequests);
        this.lowActiveRequests = Math.max(1, Math.min(lowActiveRequests, this.highActiveRequests - 1));
        this.highDbWaiting = Math.max(1, highDbWaiting);
        this.lowDbWaiting = Math.max(0, Math.min(lowDbWaiting, this.highDbWaiting - 1));
        this.highJobBacklog = Math.max(5, highJobBacklog);
        this.lowJobBacklog = Math.max(1, Math.min(lowJobBacklog, this.highJobBacklog - 1));
        this.hardMaxActiveRequests = Math.max(this.highActiveRequests + 10, hardMaxActiveRequests);
        this.objectMapper = objectMapper;
        this.runtimeTelemetry = runtimeTelemetry;
        this.jobStore = jobStore;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (isAlwaysExemptProbeOrControl(uri)) {
            filterChain.doFilter(request, response);
            return;
        }

        int currentInFlight = inFlight.incrementAndGet();
        try {
            if (!enabled) {
                filterChain.doFilter(request, response);
                return;
            }

            if (currentInFlight > hardMaxActiveRequests) {
                emergencyRejectedCount.incrementAndGet();
                writeThrottleError(
                        response,
                        429,
                        "SERVER_THROTTLED",
                        "Hệ thống đang vượt trần tải khẩn cấp. Vui lòng thử lại sau ít giây.",
                        uri,
                        3
                );
                return;
            }

            boolean isShedding = evaluateHysteresisState(currentInFlight);
            if (isShedding && isDeferrableNonEssentialRequest(request.getMethod(), uri)) {
                shedNonEssentialCount.incrementAndGet();
                writeThrottleError(
                        response,
                        HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                        "SERVER_LOAD_SHEDDING",
                        "Hệ thống đang ưu tiên tài nguyên cho mua sắm và đặt hàng cốt lõi; tác vụ nặng tạm hoãn.",
                        uri,
                        5
                );
                return;
            }

            filterChain.doFilter(request, response);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    public boolean evaluateHysteresisState(int currentInFlight) {
        int dbWaiting = readDbWaitingThreads();
        long activeJobs = readCachedActiveJobs();

        boolean currentlyShedding = shedding.get();
        if (!currentlyShedding) {
            if (currentInFlight >= highActiveRequests
                    || dbWaiting >= highDbWaiting
                    || activeJobs >= highJobBacklog) {
                if (shedding.compareAndSet(false, true)) {
                    stateTransitionsCount.incrementAndGet();
                }
                return true;
            }
            return false;
        } else {
            // Hysteresis recovery: ONLY return to NORMAL once ALL signals drop to or below Low thresholds!
            if (currentInFlight <= lowActiveRequests
                    && dbWaiting >= 0 && dbWaiting <= lowDbWaiting
                    && activeJobs >= 0 && activeJobs <= lowJobBacklog) {
                if (shedding.compareAndSet(true, false)) {
                    stateTransitionsCount.incrementAndGet();
                }
                return false;
            }
            return true;
        }
    }

    public static boolean isDeferrableNonEssentialRequest(String method, String uri) {
        if (uri == null) {
            return false;
        }
        if (("POST".equalsIgnoreCase(method)
                && (uri.equals("/api/admin/report-jobs") || uri.equals("/api/admin/import-jobs")))
                || uri.startsWith("/api/admin/benchmark-sync/")
                || uri.startsWith("/api/admin/integrations/legacy-orders/")
                || uri.startsWith("/api/admin/messaging/")) {
            return true;
        }
        return "POST".equalsIgnoreCase(method) && "/api/orders/shipping-quotes".equals(uri);
    }

    private static boolean isAlwaysExemptProbeOrControl(String uri) {
        if (uri == null) {
            return true;
        }
        return "/api/health".equals(uri)
                || uri.startsWith("/api/internal/")
                || uri.startsWith("/api/admin/benchmark-resilience");
    }

    private int readDbWaitingThreads() {
        if (runtimeTelemetry == null) {
            return 0;
        }
        try {
            RuntimeTelemetryPort.PoolStats pool = runtimeTelemetry.snapshot().primaryPool();
            return pool != null ? pool.waiting() : 0;
        } catch (RuntimeException unavailable) {
            return -1;
        }
    }

    private synchronized long readCachedActiveJobs() {
        if (jobStore == null) {
            return 0L;
        }
        long now = System.currentTimeMillis();
        if (now - lastJobProbeAtMs < 500L) {
            return cachedActiveJobs;
        }
        lastJobProbeAtMs = now;
        try {
            cachedActiveJobs = jobStore.countActiveJobs();
        } catch (RuntimeException unavailable) {
            cachedActiveJobs = -1L;
        }
        return cachedActiveJobs;
    }

    private void writeThrottleError(
            HttpServletResponse response,
            int status,
            String code,
            String message,
            String path,
            int retryAfterSec
    ) throws IOException {
        response.setStatus(status);
        response.setHeader("Retry-After", String.valueOf(retryAfterSec));
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("timestamp", Instant.now().toString());
        error.put("status", status);
        error.put("code", code);
        error.put("message", message);
        error.put("path", path);
        error.put("fields", null);
        objectMapper.writeValue(response.getWriter(), error);
    }

    @Override
    public ThrottlingSnapshot snapshot() {
        return new ThrottlingSnapshot(
                enabled,
                shedding.get() ? "SHEDDING" : "NORMAL",
                inFlight.get(),
                highActiveRequests,
                lowActiveRequests,
                shedNonEssentialCount.get(),
                emergencyRejectedCount.get(),
                stateTransitionsCount.get()
        );
    }

    @Override
    public void reconfigureForBenchmark(
            Boolean enabled,
            Integer highActive,
            Integer lowActive,
            Integer highDbWait,
            Integer lowDbWait,
            boolean resetMetrics
    ) {
        if (enabled != null) {
            this.enabled = enabled;
        }
        if (highActive != null) {
            this.highActiveRequests = Math.max(2, highActive);
            this.hardMaxActiveRequests = Math.max(this.highActiveRequests + 50, this.hardMaxActiveRequests);
        }
        if (lowActive != null) {
            this.lowActiveRequests = Math.max(1, Math.min(lowActive, this.highActiveRequests - 1));
        }
        if (highDbWait != null) {
            this.highDbWaiting = Math.max(1, highDbWait);
        }
        if (lowDbWait != null) {
            this.lowDbWaiting = Math.max(0, Math.min(lowDbWait, this.highDbWaiting - 1));
        }
        if (resetMetrics) {
            shedding.set(false);
            shedNonEssentialCount.set(0L);
            emergencyRejectedCount.set(0L);
            stateTransitionsCount.set(0L);
        }
    }
}
