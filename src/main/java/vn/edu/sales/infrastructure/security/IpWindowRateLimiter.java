package vn.edu.sales.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class IpWindowRateLimiter extends OncePerRequestFilter {

    private final int maxRequestsPerMinute;
    private final ObjectMapper objectMapper;
    private final Map<String, WindowCounter> counters = new ConcurrentHashMap<>();

    public IpWindowRateLimiter(
            int maxRequestsPerMinute,
            ObjectMapper objectMapper
    ) {
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.objectMapper = objectMapper;
    }

    private static class WindowCounter {
        private long windowStart;
        private int count;

        private boolean isExpired(long currentTime) {
            return currentTime - windowStart >= 60_000;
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

        String ip = request.getRemoteAddr();

        long currentTime = System.currentTimeMillis();

        WindowCounter counter = counters.computeIfAbsent(
                ip,
                key -> {
                    WindowCounter newCounter = new WindowCounter();
                    newCounter.windowStart = currentTime;
                    return newCounter;
                }
        );

        synchronized (counter) {
            //reset
            if (counter.isExpired(currentTime)) {
                counter.reset(currentTime);
            }

            //limit
            if (counter.count >= maxRequestsPerMinute) {
                response.setStatus(429);
                response.setContentType("application/json;charset=UTF-8");

                Map<String, Object> error = new LinkedHashMap<>();
                error.put("timestamp", java.time.Instant.now());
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

}
