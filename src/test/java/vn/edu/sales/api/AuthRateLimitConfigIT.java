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
        "app.security.rate-limit.trusted-proxies=172.16.0.0/12"
})
@AutoConfigureMockMvc
class AuthRateLimitConfigIT {
    @Autowired MockMvc mvc;

    @Test
    void untrustedCallerCannotSpoofForwardingHeadersToBypassLimit() throws Exception {
        String payload = "{\"email\":\"nobody@example.test\",\"password\":\"Wrong@123456\"}";
        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/api/auth/login")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.42");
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
                            req.setRemoteAddr("198.51.100.42");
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
    void trustedReverseProxyIsolatesDistinctClientIpsBehindProxy() throws Exception {
        String payload = "{\"email\":\"nobody@example.test\",\"password\":\"Wrong@123456\"}";
        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/api/auth/login")
                            .with(req -> {
                                req.setRemoteAddr("172.18.0.5");
                                return req;
                            })
                            .header("X-Real-IP", "203.0.113.10")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isUnauthorized());
        }

        // Client A (203.0.113.10) via trusted proxy is now rate-limited
        mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("172.18.0.5");
                            return req;
                        })
                        .header("X-Real-IP", "203.0.113.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isTooManyRequests());

        // Client B (203.0.113.20) arriving through the EXACT SAME trusted proxy (172.18.0.5) is NOT blocked!
        mvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr("172.18.0.5");
                            return req;
                        })
                        .header("X-Real-IP", "203.0.113.20")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized());
    }
}
