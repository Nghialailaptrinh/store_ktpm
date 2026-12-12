package vn.edu.sales.infrastructure.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Propagates X-Request-Id across Gateway -> BFF -> Spring Boot API and binds it into SLF4J MDC.
 */
public class RequestCorrelationFilter extends OncePerRequestFilter {
    public static final String HEADER_NAME = "X-Request-Id";
    public static final String SERVED_BY_HEADER = "X-Served-By";
    public static final String MDC_KEY = "requestId";
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    private final String instanceId;

    public RequestCorrelationFilter() {
        this("");
    }

    public RequestCorrelationFilter(String instanceId) {
        this.instanceId = instanceId != null ? instanceId.trim() : "";
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String incoming = request.getHeader(HEADER_NAME);
        String correlationId = (incoming != null && SAFE_ID.matcher(incoming).matches())
                ? incoming
                : UUID.randomUUID().toString();
        response.setHeader(HEADER_NAME, correlationId);
        if (!instanceId.isEmpty() && !"/api/health".equals(request.getRequestURI())) {
            response.setHeader(SERVED_BY_HEADER, instanceId);
        }
        MDC.put(MDC_KEY, correlationId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }
}
