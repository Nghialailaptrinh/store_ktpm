package vn.edu.sales.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fixed-window per-client rate limiter for /api/auth/** with bounded memory eviction
 * and explicit trusted-proxy CIDR verification (F07):
 * - Direct untrusted callers cannot spoof X-Real-IP / X-Forwarded-For.
 * - Requests arriving from a configured trusted reverse proxy (Nginx Gatekeeper)
 *   use the proxy-verified X-Real-IP so distinct clients do not share a single proxy bucket.
 */
public class IpWindowRateLimiter extends OncePerRequestFilter {
    private static final long WINDOW_MILLIS = 60_000L;
    private static final int MAX_TRACKED_IPS = 10_000;
    private static final long CLEANUP_INTERVAL = 256L;

    private final int maxRequestsPerMinute;
    private final ObjectMapper objectMapper;
    private final List<CidrBlock> trustedProxies;
    private final Map<String, WindowCounter> counters = new ConcurrentHashMap<>();
    private final AtomicLong requestSequence = new AtomicLong();

    public IpWindowRateLimiter(int maxRequestsPerMinute, ObjectMapper objectMapper) {
        this(maxRequestsPerMinute, objectMapper, "");
    }

    public IpWindowRateLimiter(int maxRequestsPerMinute, ObjectMapper objectMapper, String trustedProxyCidrs) {
        if (maxRequestsPerMinute <= 0) {
            throw new IllegalArgumentException("app.security.rate-limit.max-requests-per-minute phải > 0");
        }
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.objectMapper = objectMapper;
        this.trustedProxies = parseCidrs(trustedProxyCidrs);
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

        String clientIp = resolveClientIp(request);
        long currentTime = System.currentTimeMillis();

        if ((requestSequence.incrementAndGet() & (CLEANUP_INTERVAL - 1)) == 0
                || counters.size() > MAX_TRACKED_IPS) {
            evictExpired(currentTime);
        }

        WindowCounter counter = counters.computeIfAbsent(clientIp, key -> new WindowCounter(currentTime));
        synchronized (counter) {
            if (counter.isExpired(currentTime)) {
                counter.reset(currentTime);
            }
            if (counter.count >= maxRequestsPerMinute) {
                long retryAfterSec = Math.max(1L, (WINDOW_MILLIS - (currentTime - counter.windowStart) + 999L) / 1000L);
                response.setStatus(429);
                response.setHeader("Retry-After", String.valueOf(retryAfterSec));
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

    String resolveClientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return "unknown";
        }
        if (isTrustedProxy(remoteAddr)) {
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) {
                return realIp.trim();
            }
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int comma = xff.indexOf(',');
                return (comma >= 0 ? xff.substring(0, comma) : xff).trim();
            }
        }
        return remoteAddr;
    }

    private boolean isTrustedProxy(String ip) {
        if (trustedProxies.isEmpty()) {
            return false;
        }
        byte[] addr = parseIpv4(ip);
        if (addr == null) {
            return false;
        }
        for (CidrBlock block : trustedProxies) {
            if (block.matches(addr)) {
                return true;
            }
        }
        return false;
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

    private static List<CidrBlock> parseCidrs(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<CidrBlock> blocks = new ArrayList<>();
        for (String token : raw.split(",")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("/", 2);
            byte[] base = parseIpv4(parts[0]);
            if (base == null) {
                throw new IllegalArgumentException("CIDR trusted proxy không hợp lệ: " + trimmed);
            }
            int prefix = parts.length == 2 ? Integer.parseInt(parts[1]) : 32;
            if (prefix < 0 || prefix > 32) {
                throw new IllegalArgumentException("Prefix CIDR không hợp lệ: " + trimmed);
            }
            blocks.add(new CidrBlock(toInt(base), prefix == 0 ? 0 : (~0 << (32 - prefix))));
        }
        return List.copyOf(blocks);
    }

    private static byte[] parseIpv4(String ip) {
        try {
            String[] octets = ip.trim().split("\\.");
            if (octets.length != 4) {
                return null;
            }
            InetAddress parsed = InetAddress.getByName(ip.trim());
            byte[] bytes = parsed.getAddress();
            return bytes.length == 4 ? bytes : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static int toInt(byte[] b) {
        return ((b[0] & 0xFF) << 24)
                | ((b[1] & 0xFF) << 16)
                | ((b[2] & 0xFF) << 8)
                | (b[3] & 0xFF);
    }

    private record CidrBlock(int maskedNetwork, int mask) {
        CidrBlock {
            maskedNetwork = maskedNetwork & mask;
        }

        boolean matches(byte[] addr) {
            return (toInt(addr) & mask) == maskedNetwork;
        }
    }
}
