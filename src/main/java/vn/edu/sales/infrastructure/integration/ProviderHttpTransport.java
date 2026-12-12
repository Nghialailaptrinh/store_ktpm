package vn.edu.sales.infrastructure.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import vn.edu.sales.infrastructure.security.RequestCorrelationFilter;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * Low-level HTTP transport shared by Anti-Corruption Layer adapters.
 * Propagates {@code X-Request-Id} correlation header and optional {@code X-Provider-Api-Key}
 * without logging sensitive credentials.
 */
public final class ProviderHttpTransport {
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private volatile String baseUrl;
    private volatile String providerApiKey;
    private final Duration readTimeout;
    private final Duration unguardedReadTimeout;

    public ProviderHttpTransport(
            String baseUrl,
            String providerApiKey,
            Duration connectTimeout,
            Duration readTimeout,
            ObjectMapper objectMapper
    ) {
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.providerApiKey = providerApiKey != null ? providerApiKey.trim() : "";
        this.readTimeout = readTimeout;
        this.unguardedReadTimeout = Duration.ofSeconds(12);
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = trimTrailingSlash(baseUrl);
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setProviderApiKey(String providerApiKey) {
        this.providerApiKey = providerApiKey != null ? providerApiKey.trim() : "";
    }

    public boolean hasProviderApiKey() {
        return !this.providerApiKey.isEmpty();
    }

    public JsonNode getJson(String path, Map<String, String> extraHeaders, boolean applyResilienceTimeout) {
        HttpRequest.Builder req = newRequest(path, extraHeaders, applyResilienceTimeout).GET();
        return execute(req.build());
    }

    public JsonNode postJson(
            String path,
            Object payload,
            Map<String, String> extraHeaders,
            boolean applyResilienceTimeout
    ) {
        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(payload);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Không thể serialize dữ liệu gửi sang provider", ex);
        }
        HttpRequest.Builder req = newRequest(path, extraHeaders, applyResilienceTimeout)
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes));
        return execute(req.build());
    }

    private HttpRequest.Builder newRequest(
            String path,
            Map<String, String> extraHeaders,
            boolean applyResilienceTimeout
    ) {
        String corrId = MDC.get(RequestCorrelationFilter.MDC_KEY);
        if (corrId == null || corrId.isBlank()) {
            corrId = UUID.randomUUID().toString();
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(applyResilienceTimeout ? readTimeout : unguardedReadTimeout)
                .header(RequestCorrelationFilter.HEADER_NAME, corrId)
                .header("Accept", "application/json");
        String apiKey = this.providerApiKey;
        if (!apiKey.isEmpty()) {
            builder.header("X-Provider-Api-Key", apiKey);
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                if (entry.getValue() != null) {
                    builder.header(entry.getKey(), entry.getValue());
                }
            }
        }
        return builder;
    }

    private JsonNode execute(HttpRequest request) {
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException timeoutEx) {
            throw new ProviderTransientException(
                    504,
                    null,
                    true,
                    "Quá thời gian chờ phản hồi từ dịch vụ bên ngoài",
                    timeoutEx
            );
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new ProviderTransientException(503, null, false, "Kết nối dịch vụ bên ngoài bị gián đoạn", ie);
        } catch (IOException ioEx) {
            throw new ProviderTransientException(
                    503,
                    null,
                    false,
                    "Không thể kết nối tới dịch vụ bên ngoài: " + ioEx.getMessage(),
                    ioEx
            );
        }

        int status = response.statusCode();
        JsonNode jsonBody = parseJsonSafely(response.body());

        if (status >= 200 && status < 300) {
            return jsonBody;
        }
        if (status == 429) {
            int retryAfter = response.headers().firstValue("Retry-After")
                    .map(v -> {
                        try {
                            return Integer.parseInt(v.trim());
                        } catch (NumberFormatException e) {
                            return 1;
                        }
                    })
                    .orElse(1);
            throw new ProviderTransientException(429, retryAfter, false, "Dịch vụ bên ngoài vượt hạn mức (HTTP 429)", null);
        }
        if (status >= 500) {
            throw new ProviderTransientException(
                    status,
                    null,
                    false,
                    "Dịch vụ bên ngoài trả lỗi tạm thời HTTP " + status,
                    null
            );
        }
        throw new ProviderClientException(status, jsonBody, "Provider từ chối yêu cầu (HTTP " + status + ")");
    }

    private JsonNode parseJsonSafely(String raw) {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ignored) {
            return objectMapper.createObjectNode();
        }
    }

    private static String trimTrailingSlash(String url) {
        if (url == null || url.isBlank()) {
            return "http://127.0.0.1:18090";
        }
        String t = url.trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }
}
