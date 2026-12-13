package vn.edu.sales.infrastructure.integration;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.core.IntervalBiFunction;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import vn.edu.sales.application.port.out.ResilienceTelemetryPort;
import vn.edu.sales.domain.exception.ExternalProviderTimeoutUnknownException;
import vn.edu.sales.domain.exception.ExternalProviderUnavailableException;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Coordinates Resilience4j Retry, Circuit Breaker, Semaphore Bulkhead, and Outbound Rate Limiter
 * across external provider integrations (`shippingProvider`, `paymentProvider`, `emailProvider`, `legacyProvider`).
 *
 * Supports configurable evaluation modes (`R0`, `R1`, `R2`, `R3`) for controlled A/B benchmarking (BM-P3-07, BM-P3-08):
 *   - R0: Direct unguarded HTTP call (no short timeout, no retry, no circuit breaker, no bulkhead)
 *   - R1: Timeout + Retry (exponential backoff + jitter; retries transient errors only)
 *   - R2: Timeout + Retry + Circuit Breaker (Retry stops immediately when CircuitBreaker is OPEN)
 *   - R3: Timeout + Retry + Circuit Breaker + Semaphore Bulkhead (resource isolation per provider)
 */
public class ProviderResilienceCoordinator implements ResilienceTelemetryPort {
    public static final String SHIPPING = "shippingProvider";
    public static final String PAYMENT = "paymentProvider";
    public static final String EMAIL = "emailProvider";
    public static final String LEGACY = "legacyProvider";
    private static final String SHARED_BULKHEAD = "sharedProviderPool";

    public static final List<String> ALL_PROVIDERS = List.of(SHIPPING, PAYMENT, EMAIL, LEGACY);

    private volatile String resilienceMode;
    private volatile boolean bulkheadIsolated;
    private volatile boolean outboundEmailRateLimitEnabled;
    private volatile ProviderHttpTransport transport;

    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final Map<String, Retry> readRetries = new ConcurrentHashMap<>();
    private final Map<String, Retry> mutationRetries = new ConcurrentHashMap<>();
    private final Map<String, Bulkhead> bulkheads = new ConcurrentHashMap<>();
    private final Bulkhead sharedBulkhead;
    private final RateLimiter emailRateLimiter;
    private final int configuredGlobalEmailRateLimitRps;
    private final int emailConsumerInstances;
    private final int effectivePerInstanceEmailRateLimitRps;

    private final Map<String, AtomicLong> retryAttemptCounters = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> bulkheadRejectedCounters = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> lastLatencyMsMap = new ConcurrentHashMap<>();

    public ProviderResilienceCoordinator(
            String resilienceMode,
            boolean bulkheadIsolated,
            boolean outboundEmailRateLimitEnabled,
            int maxRetryAttempts,
            long retryInitialBackoffMs,
            int cbSlidingWindowSize,
            int cbMinCalls,
            float cbFailureRateThreshold,
            long cbWaitOpenMs,
            int cbHalfOpenCalls,
            int shippingBulkheadMax,
            int paymentBulkheadMax,
            int emailBulkheadMax,
            long bulkheadMaxWaitMs,
            int emailRateLimitRps,
            long emailRateLimitWaitMs
    ) {
        this(
                resilienceMode,
                bulkheadIsolated,
                outboundEmailRateLimitEnabled,
                maxRetryAttempts,
                retryInitialBackoffMs,
                cbSlidingWindowSize,
                cbMinCalls,
                cbFailureRateThreshold,
                cbWaitOpenMs,
                cbHalfOpenCalls,
                shippingBulkheadMax,
                paymentBulkheadMax,
                emailBulkheadMax,
                bulkheadMaxWaitMs,
                emailRateLimitRps,
                1,
                emailRateLimitWaitMs
        );
    }

    public ProviderResilienceCoordinator(
            String resilienceMode,
            boolean bulkheadIsolated,
            boolean outboundEmailRateLimitEnabled,
            int maxRetryAttempts,
            long retryInitialBackoffMs,
            int cbSlidingWindowSize,
            int cbMinCalls,
            float cbFailureRateThreshold,
            long cbWaitOpenMs,
            int cbHalfOpenCalls,
            int shippingBulkheadMax,
            int paymentBulkheadMax,
            int emailBulkheadMax,
            long bulkheadMaxWaitMs,
            int emailRateLimitRps,
            int emailConsumerInstances,
            long emailRateLimitWaitMs
    ) {
        this.resilienceMode = normalizeMode(resilienceMode);
        this.bulkheadIsolated = bulkheadIsolated;
        this.outboundEmailRateLimitEnabled = outboundEmailRateLimitEnabled;

        CircuitBreakerConfig cbCfg = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(Math.max(4, cbSlidingWindowSize))
                .minimumNumberOfCalls(Math.max(2, cbMinCalls))
                .failureRateThreshold(cbFailureRateThreshold)
                .waitDurationInOpenState(Duration.ofMillis(Math.max(200L, cbWaitOpenMs)))
                .permittedNumberOfCallsInHalfOpenState(Math.max(1, cbHalfOpenCalls))
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .recordExceptions(ProviderTransientException.class)
                .ignoreExceptions(
                        ProviderClientException.class,
                        IllegalArgumentException.class
                )
                .build();

        IntervalFunction backoff = IntervalFunction.ofExponentialRandomBackoff(
                Math.max(20L, retryInitialBackoffMs), 2.0, 0.35
        );
        // Respect provider Retry-After header when present and within bounded short-wait budget (<= 2s).
        IntervalBiFunction<Object> retryInterval = (attempt, either) -> {
            if (either != null && either.isLeft()
                    && either.getLeft() instanceof ProviderTransientException pte
                    && pte.retryAfterSeconds() != null
                    && pte.retryAfterSeconds() > 0) {
                return pte.retryAfterSeconds() * 1000L;
            }
            return backoff.apply(attempt);
        };

        RetryConfig readRetryCfg = RetryConfig.custom()
                .maxAttempts(Math.max(1, maxRetryAttempts))
                .intervalBiFunction(retryInterval)
                .retryOnException(ex -> ex instanceof ProviderTransientException pte
                        && (pte.retryAfterSeconds() == null || pte.retryAfterSeconds() <= 2))
                .build();

        // Mutation retry NEVER retries a timeout-after-send (`timedOutAfterSend == true`) so indeterminate
        // payment timeouts transition cleanly to UNKNOWN rather than risking uncoordinated re-execution.
        RetryConfig mutationRetryCfg = RetryConfig.custom()
                .maxAttempts(Math.max(1, maxRetryAttempts))
                .intervalBiFunction(retryInterval)
                .retryOnException(ex -> ex instanceof ProviderTransientException pte
                        && !pte.timedOutAfterSend()
                        && (pte.retryAfterSeconds() == null || pte.retryAfterSeconds() <= 2))
                .build();

        for (String key : ALL_PROVIDERS) {
            retryAttemptCounters.put(key, new AtomicLong());
            bulkheadRejectedCounters.put(key, new AtomicLong());
            lastLatencyMsMap.put(key, new AtomicLong(-1L));

            breakers.put(key, CircuitBreaker.of(key, cbCfg));

            Retry rRead = Retry.of(key + "-read", readRetryCfg);
            rRead.getEventPublisher().onRetry(ev -> retryAttemptCounters.get(key).incrementAndGet());
            readRetries.put(key, rRead);

            Retry rMut = Retry.of(key + "-mut", mutationRetryCfg);
            rMut.getEventPublisher().onRetry(ev -> retryAttemptCounters.get(key).incrementAndGet());
            mutationRetries.put(key, rMut);

            int maxConc = switch (key) {
                case SHIPPING -> Math.max(1, shippingBulkheadMax);
                case PAYMENT -> Math.max(1, paymentBulkheadMax);
                case EMAIL -> Math.max(1, emailBulkheadMax);
                default -> Math.max(1, shippingBulkheadMax);
            };
            Bulkhead bh = Bulkhead.of(key, BulkheadConfig.custom()
                    .maxConcurrentCalls(maxConc)
                    .maxWaitDuration(Duration.ofMillis(Math.max(0L, bulkheadMaxWaitMs)))
                    .build());
            bh.getEventPublisher().onCallRejected(ev -> bulkheadRejectedCounters.get(key).incrementAndGet());
            bulkheads.put(key, bh);
        }

        this.sharedBulkhead = Bulkhead.of(SHARED_BULKHEAD, BulkheadConfig.custom()
                .maxConcurrentCalls(Math.max(2, shippingBulkheadMax + paymentBulkheadMax))
                .maxWaitDuration(Duration.ofMillis(Math.max(0L, bulkheadMaxWaitMs)))
                .build());

        // Controlled quota partitioning across competing consumer instances (F09.3):
        // Divides the global email provider quota (`emailRateLimitRps`, e.g., 18 req/s below a 20 req/s provider limit)
        // across `emailConsumerInstances` so N competing workers never multiply the aggregate outbound rate to N * quota.
        this.configuredGlobalEmailRateLimitRps = Math.max(1, emailRateLimitRps);
        this.emailConsumerInstances = Math.max(1, emailConsumerInstances);
        int safeRps = Math.max(1, this.configuredGlobalEmailRateLimitRps / this.emailConsumerInstances);
        this.effectivePerInstanceEmailRateLimitRps = safeRps;
        long interPermitNanos = Math.max(1_000_000L, (1_000_000_000L + safeRps - 1L) / safeRps);
        this.emailRateLimiter = RateLimiter.of("emailOutboundQuota", RateLimiterConfig.custom()
                .limitForPeriod(1)
                .limitRefreshPeriod(Duration.ofNanos(interPermitNanos))
                .timeoutDuration(Duration.ofMillis(Math.max(0L, emailRateLimitWaitMs)))
                .build());
    }

    public int effectivePerInstanceEmailRateLimitRps() {
        return effectivePerInstanceEmailRateLimitRps;
    }

    public int emailConsumerInstances() {
        return emailConsumerInstances;
    }

    public void setResilienceMode(String mode) {
        this.resilienceMode = normalizeMode(mode);
    }

    public void setBulkheadIsolated(boolean isolated) {
        this.bulkheadIsolated = isolated;
    }

    public void setOutboundEmailRateLimitEnabled(boolean enabled) {
        this.outboundEmailRateLimitEnabled = enabled;
    }

    public boolean isOutboundEmailRateLimitEnabled() {
        return outboundEmailRateLimitEnabled;
    }

    public void attachTransport(ProviderHttpTransport transport) {
        this.transport = transport;
    }

    @Override
    public void reconfigureOutboundTargetForBenchmark(
            String outboundBaseUrl,
            String outboundProviderApiKey
    ) {
        ProviderHttpTransport t = this.transport;
        if (t == null) {
            return;
        }
        if (outboundBaseUrl != null && !outboundBaseUrl.isBlank()) {
            t.setBaseUrl(outboundBaseUrl);
        }
        if (outboundProviderApiKey != null) {
            t.setProviderApiKey(outboundProviderApiKey);
        }
    }

    @Override
    public String outboundBaseUrl() {
        ProviderHttpTransport t = this.transport;
        return t != null ? t.getBaseUrl() : "";
    }

    @Override
    public boolean outboundHasProviderApiKey() {
        ProviderHttpTransport t = this.transport;
        return t != null && t.hasProviderApiKey();
    }

    @Override
    public void reconfigureForBenchmark(
            String mode,
            Boolean isolated,
            Boolean emailRateLimit,
            boolean resetMetrics
    ) {
        if (mode != null && !mode.isBlank()) {
            setResilienceMode(mode);
        }
        if (isolated != null) {
            setBulkheadIsolated(isolated);
        }
        if (emailRateLimit != null) {
            setOutboundEmailRateLimitEnabled(emailRateLimit);
        }
        if (resetMetrics) {
            resetAllMetricsAndBreakers();
        }
    }

    public void resetAllMetricsAndBreakers() {
        for (String key : ALL_PROVIDERS) {
            breakers.get(key).reset();
            retryAttemptCounters.get(key).set(0L);
            bulkheadRejectedCounters.get(key).set(0L);
            lastLatencyMsMap.get(key).set(-1L);
        }
    }

    public CircuitBreaker circuitBreaker(String providerKey) {
        return breakers.get(providerKey);
    }

    /**
     * Executes an outbound provider call with the active resilience stack (`R0`..`R3`).
     *
     * @param providerKey               one of {@code shippingProvider}, {@code paymentProvider}, {@code emailProvider}, {@code legacyProvider}
     * @param safeTimeoutRetryOperation {@code true} for idempotent reads/quotes; {@code false} for mutating charges where timeout -> {@code UNKNOWN}
     * @param callWithTimeoutFlag       receives {@code applyShortTimeout = (mode != R0)}
     */
    public <T> T execute(
            String providerKey,
            boolean safeTimeoutRetryOperation,
            Function<Boolean, T> callWithTimeoutFlag
    ) {
        String mode = this.resilienceMode;
        boolean applyShortTimeout = !"R0".equals(mode);
        AtomicBoolean bulkheadEntered = new AtomicBoolean(false);

        Supplier<T> coreCall = () -> {
            long t0 = System.nanoTime();
            try {
                if (EMAIL.equals(providerKey) && outboundEmailRateLimitEnabled) {
                    RateLimiter.waitForPermission(emailRateLimiter);
                }
                return callWithTimeoutFlag.apply(applyShortTimeout);
            } finally {
                lastLatencyMsMap.get(providerKey).set((System.nanoTime() - t0) / 1_000_000L);
            }
        };

        Supplier<T> decorated = coreCall;
        if ("R2".equals(mode) || "R3".equals(mode)) {
            CircuitBreaker cb = breakers.get(providerKey);
            decorated = CircuitBreaker.decorateSupplier(cb, decorated);
        }
        if ("R1".equals(mode) || "R2".equals(mode) || "R3".equals(mode)) {
            Retry retry = safeTimeoutRetryOperation
                    ? readRetries.get(providerKey)
                    : mutationRetries.get(providerKey);
            decorated = Retry.decorateSupplier(retry, decorated);
        }
        if ("R3".equals(mode)) {
            Bulkhead bh = bulkheadIsolated ? bulkheads.get(providerKey) : sharedBulkhead;
            Supplier<T> inner = decorated;
            decorated = Bulkhead.decorateSupplier(bh, () -> {
                bulkheadEntered.set(true);
                return inner.get();
            });
        }

        try {
            return decorated.get();
        } catch (CallNotPermittedException openEx) {
            throw new ExternalProviderUnavailableException(
                    providerKey,
                    "PROVIDER_CIRCUIT_OPEN",
                    "Dịch vụ bên ngoài (" + providerKey + ") đang tạm ngắt mạch bảo vệ (Circuit Breaker OPEN). Vui lòng thử lại sau.",
                    5,
                    openEx
            );
        } catch (BulkheadFullException bhEx) {
            if (!bulkheadIsolated) {
                bulkheadRejectedCounters.get(providerKey).incrementAndGet();
            }
            throw new ExternalProviderUnavailableException(
                    providerKey,
                    "PROVIDER_BULKHEAD_FULL",
                    "Ngân sách kết nối đồng thời tới dịch vụ (" + providerKey + ") đã đầy (Bulkhead). Vui lòng thử lại sau.",
                    3,
                    bhEx
            );
        } catch (RequestNotPermitted rlEx) {
            throw new ExternalProviderUnavailableException(
                    providerKey,
                    "OUTBOUND_RATE_LIMIT_EXCEEDED",
                    "Tốc độ gửi ra dịch vụ (" + providerKey + ") đã chạm ngưỡng điều tốc an toàn (Outbound Rate Limiter).",
                    1,
                    rlEx
            );
        } catch (ProviderTransientException transientEx) {
            if (!safeTimeoutRetryOperation && transientEx.timedOutAfterSend()) {
                throw new ExternalProviderTimeoutUnknownException(
                        providerKey,
                        "Cổng thanh toán phản hồi quá thời gian chờ; trạng thái giao dịch được giữ ở UNKNOWN chờ đối soát.",
                        transientEx
                );
            }
            int retrySec = transientEx.retryAfterSeconds() != null ? transientEx.retryAfterSeconds() : 3;
            String code = transientEx.httpStatus() == 429 ? "PROVIDER_RATE_LIMITED" : "EXTERNAL_PROVIDER_UNAVAILABLE";
            throw new ExternalProviderUnavailableException(
                    providerKey,
                    code,
                    "Dịch vụ bên ngoài (" + providerKey + ") tạm thời không khả dụng: " + transientEx.getMessage(),
                    retrySec,
                    transientEx
            );
        }
    }

    @Override
    public String resilienceMode() {
        return resilienceMode;
    }

    @Override
    public boolean isProviderDegraded(String providerKey) {
        CircuitBreaker cb = breakers.get(providerKey);
        if (cb == null) {
            return false;
        }
        CircuitBreaker.State st = cb.getState();
        return st == CircuitBreaker.State.OPEN || st == CircuitBreaker.State.HALF_OPEN;
    }

    @Override
    public Map<String, ProviderResilienceSnapshot> snapshots() {
        Map<String, ProviderResilienceSnapshot> out = new LinkedHashMap<>();
        for (String key : ALL_PROVIDERS) {
            CircuitBreaker cb = breakers.get(key);
            CircuitBreaker.Metrics m = cb.getMetrics();
            Bulkhead bh = bulkheadIsolated ? bulkheads.get(key) : sharedBulkhead;
            Bulkhead.Metrics bm = bh.getMetrics();
            long lat = lastLatencyMsMap.get(key).get();
            float fr = m.getFailureRate();
            CircuitBreaker.State st = cb.getState();
            out.put(key, new ProviderResilienceSnapshot(
                    key,
                    st.name(),
                    fr < 0 ? null : fr,
                    m.getNumberOfBufferedCalls(),
                    m.getNumberOfFailedCalls(),
                    m.getNumberOfNotPermittedCalls(),
                    bm.getAvailableConcurrentCalls(),
                    bm.getMaxAllowedConcurrentCalls(),
                    bulkheadRejectedCounters.get(key).get(),
                    retryAttemptCounters.get(key).get(),
                    lat < 0 ? null : lat,
                    st == CircuitBreaker.State.OPEN || st == CircuitBreaker.State.HALF_OPEN
            ));
        }
        return Collections.unmodifiableMap(out);
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "R3";
        }
        String u = raw.trim().toUpperCase(Locale.ROOT);
        return List.of("R0", "R1", "R2", "R3").contains(u) ? u : "R3";
    }
}
