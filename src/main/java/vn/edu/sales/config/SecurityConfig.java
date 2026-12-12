package vn.edu.sales.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import vn.edu.sales.api.common.ApiError;
import vn.edu.sales.infrastructure.security.JwtAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;
import vn.edu.sales.infrastructure.security.IpWindowRateLimiter;
import vn.edu.sales.infrastructure.security.LoadAwareThrottlingFilter;
import vn.edu.sales.infrastructure.security.RequestCorrelationFilter;

import java.util.Arrays;
import java.util.List;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    RequestCorrelationFilter requestCorrelationFilter(
            @Value("${app.instance.id:}") String instanceId
    ) {
        return new RequestCorrelationFilter(instanceId);
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JwtAuthenticationFilter jwtFilter,
                                            IpWindowRateLimiter ipWindowRateLimiter,
                                            LoadAwareThrottlingFilter loadAwareThrottlingFilter,
                                            RequestCorrelationFilter requestCorrelationFilter,
                                            ObjectMapper objectMapper) throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers.frameOptions(frame -> frame.sameOrigin()))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, exception) -> {
                            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            response.setContentType("application/json;charset=UTF-8");
                            objectMapper.writeValue(response.getWriter(), ApiError.of(
                                    HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED",
                                    "Yêu cầu đăng nhập", request.getRequestURI()));
                        })
                        .accessDeniedHandler((request, response, exception) -> {
                            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                            response.setContentType("application/json;charset=UTF-8");
                            objectMapper.writeValue(response.getWriter(), ApiError.of(
                                    HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN",
                                    "Không đủ quyền truy cập", request.getRequestURI()));
                        }))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/**", "/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs/**", "/h2-console/**", "/error", "/api/health").permitAll()
                        .requestMatchers("/api/internal/**").access((authentication, context) -> {
                            boolean loopback = IpWindowRateLimiter.isLoopbackAddress(context.getRequest().getRemoteAddr());
                            if (loopback) {
                                return new AuthorizationDecision(true);
                            }
                            var authObj = authentication.get();
                            boolean isAdmin = authObj != null && authObj.isAuthenticated()
                                    && authObj.getAuthorities().stream()
                                    .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
                            return new AuthorizationDecision(isAdmin);
                        })
                        .requestMatchers(HttpMethod.GET, "/api/products/**").permitAll()
                        .requestMatchers("/api/cart/**", "/api/cart").hasRole("CUSTOMER")
                        .requestMatchers("/api/orders/**").hasRole("CUSTOMER")
                        .requestMatchers("/api/products/**", "/api/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(loadAwareThrottlingFilter, JwtAuthenticationFilter.class)
                .addFilterBefore(ipWindowRateLimiter, JwtAuthenticationFilter.class)
                .addFilterBefore(requestCorrelationFilter, IpWindowRateLimiter.class)
                .build();
    }
    @Bean
    CorsConfigurationSource corsConfigurationSource(
            @Value("${app.cors.allowed-origins:${CORS_ALLOWED_ORIGINS:http://localhost:3000,http://127.0.0.1:3000}}")
            String allowedOrigins
    ) {
        CorsConfiguration configuration = new CorsConfiguration();

        configuration.setAllowedOrigins(
                Arrays.stream(allowedOrigins.split(","))
                        .map(String::trim)
                        .toList()
        );

        configuration.setAllowedMethods(
                List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
        );

        configuration.setAllowedHeaders(
                List.of("*")
        );

        configuration.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source =
                new UrlBasedCorsConfigurationSource();

        source.registerCorsConfiguration("/**", configuration);

        return source;
    }

    @Bean
    IpWindowRateLimiter ipWindowRateLimiter(
            ObjectMapper objectMapper,
            @Value("${app.security.rate-limit.max-requests-per-minute:300}")
            int maxRequestsPerMinute,
            @Value("${app.security.rate-limit.trusted-proxies:}")
            String trustedProxies
    ) {
        return new IpWindowRateLimiter(maxRequestsPerMinute, objectMapper, trustedProxies);
    }

    @Bean
    LoadAwareThrottlingFilter loadAwareThrottlingFilter(
            ObjectMapper objectMapper,
            @Autowired(required = false) RuntimeTelemetryPort runtimeTelemetry,
            @Autowired(required = false) BackgroundJobStore backgroundJobStore,
            @Value("${app.security.throttling.enabled:true}") boolean enabled,
            @Value("${app.security.throttling.high-active-requests:60}") int highActiveRequests,
            @Value("${app.security.throttling.low-active-requests:25}") int lowActiveRequests,
            @Value("${app.security.throttling.high-db-waiting:4}") int highDbWaiting,
            @Value("${app.security.throttling.low-db-waiting:0}") int lowDbWaiting,
            @Value("${app.security.throttling.high-job-backlog:250}") int highJobBacklog,
            @Value("${app.security.throttling.low-job-backlog:100}") int lowJobBacklog,
            @Value("${app.security.throttling.hard-max-active-requests:180}") int hardMaxActiveRequests
    ) {
        return new LoadAwareThrottlingFilter(
                enabled,
                highActiveRequests,
                lowActiveRequests,
                highDbWaiting,
                lowDbWaiting,
                highJobBacklog,
                lowJobBacklog,
                hardMaxActiveRequests,
                objectMapper,
                runtimeTelemetry,
                backgroundJobStore
        );
    }
}
