package vn.edu.sales.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:rate-limit-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.security.rate-limit.max-requests-per-minute=3",
        "app.security.rate-limit.trusted-proxies=172.29.240.2/32,fd00:10::/64"
})
@AutoConfigureMockMvc
class AuthRateLimitConfigIT {
    @Autowired MockMvc mvc;

    @Test
    void untrustedCallerOrUntrustedPrivateContainerCannotSpoofForwardingHeadersToBypassLimit() throws Exception {
        String payload = "{\"email\":\"nobody@example.test\",\"password\":\"Wrong@123456\"}";
        // Even a sibling private-network IP (10.1.2.3 or 172.18.0.5) outside 172.29.240.2/32 is NOT trusted!
        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/api/auth/login")
                            .with(req -> {
                                req.setRemoteAddr("10.1.2.3");
                                return req;
                            })
                            .header("X-Real-IP", "8.8.8." + i)
                            .header("X-Forwarded-For", "1.1.1." + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isUnauthorized());
        }

        // 4th request from same untrusted remoteAddr is blocked despite rotating fake X-Real-IP
        mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("10.1.2.3");
                            return req;
                        })
                        .header("X-Real-IP", "9.9.9.9")
                        .header("X-Request-Id", "req-edge-test-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("X-Request-Id", "req-edge-test-01"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));

        // Non-auth catalog endpoints remain unaffected
        mvc.perform(get("/api/products").header("X-Request-Id", "req-prod-01"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "req-prod-01"));
    }

    @Test
    void trustedIpv4AndIpv6GatekeeperProxiesIsolateDistinctClientIps() throws Exception {
        String payload = "{\"email\":\"nobody@example.test\",\"password\":\"Wrong@123456\"}";
        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/api/auth/login")
                            .with(req -> {
                                req.setRemoteAddr("172.29.240.2");
                                return req;
                            })
                            .header("X-Real-IP", "203.0.113.10")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isUnauthorized());
        }

        // Client A (203.0.113.10) via exact /32 Gatekeeper IP is rate-limited
        mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("172.29.240.2");
                            return req;
                        })
                        .header("X-Real-IP", "203.0.113.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isTooManyRequests());

        // Client B (203.0.113.20) arriving through the exact same /32 Gatekeeper IP is NOT blocked
        mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("172.29.240.2");
                            return req;
                        })
                        .header("X-Real-IP", "203.0.113.20")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized());

        // IPv6 trusted proxy (fd00:10::5 inside fd00:10::/64) isolates IPv6 client 2001:db8::1 vs 2001:db8::2
        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/api/auth/login")
                            .with(req -> {
                                req.setRemoteAddr("fd00:10::5");
                                return req;
                            })
                            .header("X-Real-IP", "2001:db8::1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("fd00:10::5");
                            return req;
                        })
                        .header("X-Real-IP", "2001:db8::1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isTooManyRequests());
        mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("fd00:10::5");
                            return req;
                        })
                        .header("X-Real-IP", "2001:db8::2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void publicHealthNeverExposesTelemetryWhileInternalTelemetryAllowsLoopbackAndBlocksExternalUnauthenticated() throws Exception {
        // 1. Public /api/health returns minimal status with ZERO internal X-* telemetry headers (H05)
        mvc.perform(get("/api/health").with(req -> {
                    req.setRemoteAddr("198.51.100.77");
                    return req;
                }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(header().doesNotExist("X-Sql-Queries"))
                .andExpect(header().doesNotExist("X-Primary-Sql-Queries"))
                .andExpect(header().doesNotExist("X-Pool-Active"))
                .andExpect(header().doesNotExist("X-Pool-Idle"))
                .andExpect(header().doesNotExist("X-Cache-Hits"))
                .andExpect(header().doesNotExist("X-Cache-Evictions"))
                .andExpect(header().doesNotExist("X-Cluster-Enabled"));

        // 2. External non-loopback unauthenticated caller is denied on /api/internal/telemetry (401)
        mvc.perform(get("/api/internal/telemetry").with(req -> {
                    req.setRemoteAddr("172.29.240.2");
                    return req;
                }))
                .andExpect(status().isUnauthorized());

        // 3. Loopback Sidecar (127.0.0.1 and ::1) accesses /api/internal/telemetry with full JSON & headers
        mvc.perform(get("/api/internal/telemetry").with(req -> {
                    req.setRemoteAddr("127.0.0.1");
                    return req;
                }))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Sql-Queries"))
                .andExpect(header().exists("X-Primary-Sql-Queries"))
                .andExpect(header().exists("X-Pool-Active"))
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.database.primary.sqlQueries").isNumber());

        mvc.perform(get("/api/internal/telemetry").with(req -> {
                    req.setRemoteAddr("::1");
                    return req;
                }))
                .andExpect(status().isOk());
    }
}
