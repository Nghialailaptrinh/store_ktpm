package vn.edu.sales.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fixed-window per-IP rate limiter for /api/auth/** with bounded memory eviction.
 * Intentionally uses request.getRemoteAddr() instead of trusting unverified X-Forwarded-For headers.
 */
public class IpWindowRateLimiter extends OncePerRequestFilter {
    private static final long WINDOW_MILLIS = 60_000L;
    private static final int MAX_TRACKED_IPS = 10_000;
    private static final long CLEANUP_INTERVAL = 256L;

    private final int maxRequestsPerMinute;
    private final ObjectMapper objectMapper;
    private final Map<String, WindowCounter> counters = new ConcurrentHashMap<>();
    private final AtomicLong requestSequence = new AtomicLong();

    public IpWindowRateLimiter(int maxRequestsPerMinute, ObjectMapper objectMapper) {
        if (maxRequestsPerMinute <= 0) {
            throw new IllegalArgumentException("app.security.rate-limit.max-requests-per-minute phải > 0");
        }
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.objectMapper = objectMapper;
    }

    private static final class WindowCounter {
        private long windowStart;
        private int count;

        private WindowCounter(long windowStart) {
            this.windowStart = windowStart;
        }

        private boolean isExpired(long currentTime) {
            return currentTime - windowStart >= WINDOW_MILLIS;
        }

        private void reset(long currentTime) {
            this.windowStart = currentTime;
            this.count = 0;
        }
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/auth/")) {
            filterChain.doFilter(request, response);
            return;
        }

        String ip = request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
        long currentTime = System.currentTimeMillis();

        if ((requestSequence.incrementAndGet() & (CLEANUP_INTERVAL - 1)) == 0
                || counters.size() > MAX_TRACKED_IPS) {
            evictExpired(currentTime);
        }

        WindowCounter counter = counters.computeIfAbsent(ip, key -> new WindowCounter(currentTime));
        synchronized (counter) {
            if (counter.isExpired(currentTime)) {
                counter.reset(currentTime);
            }
            if (counter.count >= maxRequestsPerMinute) {
                response.setStatus(429);
                response.setContentType("application/json;charset=UTF-8");

                Map<String, Object> error = new LinkedHashMap<>();
                error.put("timestamp", Instant.now().toString());
                error.put("status", 429);
                error.put("code", "RATE_LIMITED");
                error.put("message", "Quá nhiều yêu cầu. Vui lòng thử lại sau.");
                error.put("path", path);
                error.put("fields", null);

                objectMapper.writeValue(response.getWriter(), error);
                return;
            }
            counter.count++;
        }

        filterChain.doFilter(request, response);
    }

    private void evictExpired(long currentTime) {
        counters.entrySet().removeIf(entry -> {
            WindowCounter c = entry.getValue();
            synchronized (c) {
                return c.isExpired(currentTime);
            }
        });
        if (counters.size() > MAX_TRACKED_IPS) {
            counters.clear();
        }
    }
}
