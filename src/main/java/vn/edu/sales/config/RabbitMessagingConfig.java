package vn.edu.sales.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.sales.application.port.out.EmailGatewayPort;
import vn.edu.sales.application.port.out.ProcessedEventStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.NotificationService;
import vn.edu.sales.infrastructure.messaging.AnalyticsEventSubscriber;
import vn.edu.sales.infrastructure.messaging.AuditEventSubscriber;
import vn.edu.sales.infrastructure.messaging.NotificationEventSubscriber;
import vn.edu.sales.infrastructure.messaging.RabbitMessagingCoordinator;
import vn.edu.sales.infrastructure.messaging.RabbitTopologyConstants;
import vn.edu.sales.infrastructure.messaging.ShippingEventSubscriber;
import vn.edu.sales.infrastructure.messaging.TransactionalEventSubscriber;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcActivityAuditStore;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcOutboxEventStore;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

@Configuration
public class RabbitMessagingConfig {

    @Bean
    AtomicLong consumerOutOfOrderSkippedCounter() {
        return new AtomicLong();
    }

    @Bean
    NotificationEventSubscriber notificationEventSubscriber(
            NotificationService notifications,
            @Autowired(required = false) UserRepository users,
            @Autowired(required = false) EmailGatewayPort emailGateway,
            @Value("${app.integration.enabled:false}") boolean externalIntegrationEnabled
    ) {
        return new NotificationEventSubscriber(notifications, users, emailGateway, externalIntegrationEnabled);
    }

    @Bean
    AnalyticsEventSubscriber analyticsEventSubscriber(
            ProcessedEventStore processedEvents,
            AtomicLong consumerOutOfOrderSkippedCounter
    ) {
        return new AnalyticsEventSubscriber(processedEvents, consumerOutOfOrderSkippedCounter);
    }

    @Bean
    ShippingEventSubscriber shippingEventSubscriber(
            ProcessedEventStore processedEvents,
            AtomicLong consumerOutOfOrderSkippedCounter
    ) {
        return new ShippingEventSubscriber(processedEvents, consumerOutOfOrderSkippedCounter);
    }

    @Bean
    AuditEventSubscriber auditEventSubscriber(JdbcActivityAuditStore auditStore) {
        return new AuditEventSubscriber(auditStore);
    }

    @Bean
    RabbitMessagingCoordinator rabbitMessagingCoordinator(
            @Value("${app.messaging.enabled:false}") boolean brokerEnabled,
            @Value("${app.messaging.consumers-enabled:true}") boolean consumersEnabled,
            @Value("${app.messaging.outbox-polling-enabled:true}") boolean outboxPollingEnabled,
            @Value("${app.instance.id:}") String instanceId,
            @Value("${app.messaging.outbox-batch-size:50}") int outboxBatchSize,
            @Value("${app.messaging.outbox-lease-seconds:30}") long outboxLeaseSeconds,
            @Value("${app.messaging.consumer-max-attempts:3}") int maxConsumerAttempts,
            @Value("${app.messaging.confirm-timeout-ms:5000}") long confirmTimeoutMs,
            @Value("${app.messaging.host:127.0.0.1}") String host,
            @Value("${app.messaging.port:5672}") int port,
            @Value("${app.messaging.username:guest}") String username,
            @Value("${app.messaging.password:guest}") String password,
            @Value("${app.messaging.virtual-host:/}") String virtualHost,
            JdbcOutboxEventStore outboxStore,
            ProcessedEventStore processedEvents,
            JdbcActivityAuditStore auditStore,
            TransactionRunner transactionRunner,
            ObjectMapper objectMapper,
            NotificationEventSubscriber notificationSubscriber,
            AnalyticsEventSubscriber analyticsSubscriber,
            ShippingEventSubscriber shippingSubscriber,
            AuditEventSubscriber auditSubscriber,
            AtomicLong consumerOutOfOrderSkippedCounter
    ) {
        CachingConnectionFactory cf = null;
        if (brokerEnabled) {
            cf = new CachingConnectionFactory(host, port);
            cf.setUsername(username);
            cf.setPassword(password);
            cf.setVirtualHost(virtualHost);
            cf.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
            cf.setPublisherReturns(true);
            cf.setConnectionTimeout(3000);
        }

        Map<String, TransactionalEventSubscriber> subscribers = new LinkedHashMap<>();
        subscribers.put(RabbitTopologyConstants.NOTIFICATION_QUEUE, notificationSubscriber);
        subscribers.put(RabbitTopologyConstants.ANALYTICS_QUEUE, analyticsSubscriber);
        subscribers.put(RabbitTopologyConstants.SHIPPING_QUEUE, shippingSubscriber);
        subscribers.put(RabbitTopologyConstants.AUDIT_QUEUE, auditSubscriber);

        return new RabbitMessagingCoordinator(
                brokerEnabled,
                consumersEnabled,
                outboxPollingEnabled,
                instanceId,
                outboxBatchSize,
                Duration.ofSeconds(outboxLeaseSeconds),
                maxConsumerAttempts,
                confirmTimeoutMs,
                cf,
                outboxStore,
                processedEvents,
                auditStore,
                transactionRunner,
                objectMapper,
                subscribers,
                consumerOutOfOrderSkippedCounter
        );
    }
}
