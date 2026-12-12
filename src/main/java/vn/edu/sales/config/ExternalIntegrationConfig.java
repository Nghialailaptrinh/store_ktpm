package vn.edu.sales.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.sales.application.port.out.CustomerCommandLock;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.EmailGatewayPort;
import vn.edu.sales.application.port.out.FulfillmentIntegrationStore;
import vn.edu.sales.application.port.out.LegacyOrderGatewayPort;
import vn.edu.sales.application.port.out.OrderRepository;
import vn.edu.sales.application.port.out.PaymentGatewayPort;
import vn.edu.sales.application.port.out.ResilienceTelemetryPort;
import vn.edu.sales.application.port.out.ShippingGatewayPort;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.OrderIntegrationService;
import vn.edu.sales.infrastructure.integration.EmailAclAdapter;
import vn.edu.sales.infrastructure.integration.LegacyOrderAclAdapter;
import vn.edu.sales.infrastructure.integration.PaymentAclAdapter;
import vn.edu.sales.infrastructure.integration.ProviderHttpTransport;
import vn.edu.sales.infrastructure.integration.ProviderResilienceCoordinator;
import vn.edu.sales.infrastructure.integration.ShippingAclAdapter;

import java.time.Duration;

@Configuration
public class ExternalIntegrationConfig {

    @Bean
    ProviderHttpTransport providerHttpTransport(
            @Value("${app.integration.base-url:http://127.0.0.1:18090}") String baseUrl,
            @Value("${app.integration.provider-api-key:}") String providerApiKey,
            @Value("${app.integration.connect-timeout-ms:500}") long connectTimeoutMs,
            @Value("${app.integration.read-timeout-ms:900}") long readTimeoutMs,
            ObjectMapper objectMapper
    ) {
        return new ProviderHttpTransport(
                baseUrl,
                providerApiKey,
                Duration.ofMillis(Math.max(100L, connectTimeoutMs)),
                Duration.ofMillis(Math.max(100L, readTimeoutMs)),
                objectMapper
        );
    }

    @Bean
    ProviderResilienceCoordinator providerResilienceCoordinator(
            ProviderHttpTransport transport,
            @Value("${app.integration.resilience-mode:R3}") String resilienceMode,
            @Value("${app.integration.bulkhead-isolated:true}") boolean bulkheadIsolated,
            @Value("${app.integration.outbound-email-rate-limit-enabled:true}") boolean outboundEmailRateLimitEnabled,
            @Value("${app.integration.retry.max-attempts:3}") int maxRetryAttempts,
            @Value("${app.integration.retry.initial-backoff-ms:120}") long retryInitialBackoffMs,
            @Value("${app.integration.circuit-breaker.sliding-window-size:10}") int cbSlidingWindowSize,
            @Value("${app.integration.circuit-breaker.minimum-calls:6}") int cbMinCalls,
            @Value("${app.integration.circuit-breaker.failure-rate-threshold:50.0}") float cbFailureRateThreshold,
            @Value("${app.integration.circuit-breaker.wait-open-ms:5000}") long cbWaitOpenMs,
            @Value("${app.integration.circuit-breaker.half-open-calls:3}") int cbHalfOpenCalls,
            @Value("${app.integration.bulkhead.shipping-max-concurrent:6}") int shippingBulkheadMax,
            @Value("${app.integration.bulkhead.payment-max-concurrent:6}") int paymentBulkheadMax,
            @Value("${app.integration.bulkhead.email-max-concurrent:8}") int emailBulkheadMax,
            @Value("${app.integration.bulkhead.max-wait-ms:40}") long bulkheadMaxWaitMs,
            @Value("${app.integration.email-rate-limit-rps:18}") int emailRateLimitRps,
            @Value("${app.integration.email-rate-limit-wait-ms:2500}") long emailRateLimitWaitMs
    ) {
        ProviderResilienceCoordinator coordinator = new ProviderResilienceCoordinator(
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
                emailRateLimitWaitMs
        );
        coordinator.attachTransport(transport);
        return coordinator;
    }

    @Bean
    ShippingGatewayPort shippingGatewayPort(
            ProviderHttpTransport transport,
            ProviderResilienceCoordinator resilience
    ) {
        return new ShippingAclAdapter(transport, resilience);
    }

    @Bean
    PaymentGatewayPort paymentGatewayPort(
            ProviderHttpTransport transport,
            ProviderResilienceCoordinator resilience
    ) {
        return new PaymentAclAdapter(transport, resilience);
    }

    @Bean
    EmailGatewayPort emailGatewayPort(
            ProviderHttpTransport transport,
            ProviderResilienceCoordinator resilience
    ) {
        return new EmailAclAdapter(transport, resilience);
    }

    @Bean
    LegacyOrderGatewayPort legacyOrderGatewayPort(
            ProviderHttpTransport transport,
            ProviderResilienceCoordinator resilience
    ) {
        return new LegacyOrderAclAdapter(transport, resilience);
    }

    @Bean
    OrderIntegrationService orderIntegrationService(
            ShippingGatewayPort shippingGateway,
            PaymentGatewayPort paymentGateway,
            LegacyOrderGatewayPort legacyGateway,
            FulfillmentIntegrationStore fulfillmentStore,
            OrderRepository orders,
            UserRepository users,
            CustomerCommandLock customerLocks,
            TransactionRunner transactions,
            ResilienceTelemetryPort resilienceTelemetry,
            DomainEventOutboxPort outbox
    ) {
        return new OrderIntegrationService(
                shippingGateway,
                paymentGateway,
                legacyGateway,
                fulfillmentStore,
                orders,
                users,
                customerLocks,
                transactions,
                resilienceTelemetry,
                outbox
        );
    }
}
