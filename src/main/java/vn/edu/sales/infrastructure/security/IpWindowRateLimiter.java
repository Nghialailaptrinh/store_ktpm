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
import java.util.regex.Pattern;

/**
 * Fixed-window per-client rate limiter for /api/auth/** with bounded memory eviction
 * and explicit IPv4/IPv6 trusted-proxy CIDR verification (F07 & H09.11.3):
 * - Direct untrusted callers cannot spoof X-Real-IP / X-Forwarded-For.
 * - Requests arriving from an explicitly configured trusted reverse proxy CIDR
 *   (e.g., Gatekeeper `/32` or `/128`) use the proxy-verified X-Real-IP.
 */
public class IpWindowRateLimiter extends OncePerRequestFilter {
    private static final long WINDOW_MILLIS = 60_000L;
    private static final int MAX_TRACKED_IPS = 10_000;
    private static final long CLEANUP_INTERVAL = 256L;
    // Matches numeric IPv4 or IPv6 literals only (prevents blocking DNS reverse lookups in InetAddress.getByName)
    private static final Pattern NUMERIC_IP_LITERAL = Pattern.compile("^[0-9a-fA-F:.]+$");

    private final int maxRequestsPerMinute;
    private final ObjectMapper objectMapper;
    private final List<CidrBlock> trustedProxies;
    private final Map<String, WindowCounter> counters = new ConcurrentHashMap<>();
    private final AtomicLong requestSequence = new AtomicLong();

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

    public static boolean isLoopbackAddress(String ip) {
        byte[] addr = parseIpLiteral(ip);
        if (addr == null) {
            return false;
        }
        if (addr.length == 4) {
            return (addr[0] & 0xFF) == 127;
        }
        if (addr.length == 16) {
            for (int i = 0; i < 15; i++) {
                if (addr[i] != 0) {
                    return false;
                }
            }
            return addr[15] == 1;
        }
        return false;
    }

    boolean isTrustedProxy(String ip) {
        if (trustedProxies.isEmpty()) {
            return false;
        }
        byte[] addr = parseIpLiteral(ip);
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
            byte[] base = parseIpLiteral(parts[0]);
            if (base == null) {
                throw new IllegalArgumentException("CIDR trusted proxy không hợp lệ: " + trimmed);
            }
            int maxBits = base.length * 8;
            int prefix;
            try {
                prefix = parts.length == 2 ? Integer.parseInt(parts[1]) : maxBits;
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Prefix CIDR không hợp lệ: " + trimmed, ex);
            }
            if (prefix < 0 || prefix > maxBits) {
                throw new IllegalArgumentException("Prefix CIDR vượt giới hạn (" + maxBits + "): " + trimmed);
            }
            blocks.add(new CidrBlock(base, prefix));
        }
        return List.copyOf(blocks);
    }

    private static byte[] parseIpLiteral(String ip) {
        if (ip == null) {
            return null;
        }
        String clean = ip.trim();
        // Strip bracketed IPv6 if present: [::1] -> ::1
        if (clean.startsWith("[") && clean.endsWith("]")) {
            clean = clean.substring(1, clean.length() - 1);
        }
        if (clean.isEmpty() || !NUMERIC_IP_LITERAL.matcher(clean).matches()) {
            return null;
        }
        if (clean.indexOf(':') < 0 && clean.split("\\.", -1).length != 4) {
            return null;
        }
        try {
            return InetAddress.getByName(clean).getAddress();
        } catch (Exception ex) {
            return null;
        }
    }

    private static final class CidrBlock {
        private final byte[] networkBytes;
        private final int prefixBits;

        CidrBlock(byte[] baseAddress, int prefixBits) {
            this.networkBytes = baseAddress.clone();
            this.prefixBits = prefixBits;
        }

        boolean matches(byte[] candidate) {
            if (candidate.length != networkBytes.length) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != networkBytes[i]) {
                    return false;
                }
            }
            int remBits = prefixBits % 8;
            if (remBits == 0) {
                return true;
            }
            int mask = (0xFF << (8 - remBits)) & 0xFF;
            return ((candidate[fullBytes] & mask) == (networkBytes[fullBytes] & mask));
        }
    }
}
