package vn.edu.sales.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.JobWorkQueuePort;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ProductImportBatchPort;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.ReportDataReadPort;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.BackgroundJobService;
import vn.edu.sales.application.service.NotificationService;
import vn.edu.sales.infrastructure.messaging.RabbitJobWorkerCoordinator;

import java.time.Clock;
import java.time.Duration;

@Configuration
public class BackgroundJobConfig {

    @Bean
    RabbitJobWorkerCoordinator rabbitJobWorkerCoordinator(
            @Value("${app.messaging.enabled:false}") boolean brokerEnabled,
            @Value("${app.jobs.worker-enabled:true}") boolean workerEnabled,
            @Value("${app.jobs.priority-isolation-enabled:true}") boolean priorityIsolationEnabled,
            @Value("${app.instance.id:}") String workerId,
            @Value("${app.jobs.high-concurrency:2}") int highConcurrency,
            @Value("${app.jobs.normal-concurrency:2}") int normalConcurrency,
            @Value("${app.jobs.low-concurrency:1}") int lowConcurrency,
            @Value("${app.jobs.fifo-concurrency:2}") int fifoConcurrency,
            @Value("${app.jobs.max-attempts:3}") int maxAttempts,
            @Value("${app.messaging.confirm-timeout-ms:5000}") long confirmTimeoutMs,
            @Value("${app.jobs.simulated-work-delay-ms:0}") long simulatedWorkDelayMs,
            @Value("${app.messaging.host:127.0.0.1}") String host,
            @Value("${app.messaging.port:5672}") int port,
            @Value("${app.messaging.username:guest}") String username,
            @Value("${app.messaging.password:guest}") String password,
            @Value("${app.messaging.virtual-host:/}") String virtualHost,
            ObjectMapper objectMapper,
            ObjectProvider<BackgroundJobService> jobServiceProvider,
            ObjectProvider<MessagingOperationsPort> messagingOperationsProvider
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
        RabbitJobWorkerCoordinator coordinator = new RabbitJobWorkerCoordinator(
                brokerEnabled,
                workerEnabled,
                priorityIsolationEnabled,
                workerId,
                highConcurrency,
                normalConcurrency,
                lowConcurrency,
                fifoConcurrency,
                maxAttempts,
                confirmTimeoutMs,
                simulatedWorkDelayMs,
                cf,
                objectMapper,
                jobServiceProvider::getObject,
                () -> {
                    MessagingOperationsPort ops = messagingOperationsProvider.getIfAvailable();
                    if (ops != null) {
                        ops.triggerOutboxPublishNow();
                    }
                }
        );
        coordinator.setOwnsConnectionFactory(cf != null);
        return coordinator;
    }

    @Bean
    BackgroundJobService backgroundJobService(
            BackgroundJobStore jobStore,
            JobWorkQueuePort workQueue,
            ObjectStoragePort storage,
            ProductImportBatchPort importBatchPort,
            ReportDataReadPort reportReadPort,
            NotificationService notifications,
            UserRepository users,
            TransactionRunner transactions,
            ProductReadCache productCache,
            @Autowired(required = false) DomainEventOutboxPort outbox,
            @Autowired(required = false) Clock clock,
            @Value("${app.storage.staging-bucket:store-staging}") String stagingBucket,
            @Value("${app.storage.verified-bucket:store-media}") String verifiedBucket,
            @Value("${app.storage.upload-url-ttl-seconds:300}") long uploadTtlSeconds,
            @Value("${app.storage.download-url-ttl-seconds:1800}") long downloadTtlSeconds,
            @Value("${app.jobs.max-csv-bytes:15728640}") long maxCsvBytes,
            @Value("${app.jobs.max-active-jobs:500}") int maxActiveJobs,
            @Value("${app.jobs.max-outbox-backlog:2000}") int maxOutboxBacklog,
            @Value("${app.jobs.import-batch-size:100}") int importBatchSize,
            @Value("${app.jobs.lease-seconds:30}") long leaseSeconds,
            @Value("${app.jobs.heartbeat-interval-ms:8000}") long heartbeatIntervalMs,
            @Value("${app.jobs.max-attempts:3}") int maxAttempts,
            @Value("${app.jobs.retry-backoff-ms:100}") long retryBackoffMs
    ) {
        return new BackgroundJobService(
                jobStore,
                workQueue,
                storage,
                importBatchPort,
                reportReadPort,
                notifications,
                users,
                transactions,
                productCache,
                outbox,
                stagingBucket,
                verifiedBucket,
                Duration.ofSeconds(uploadTtlSeconds),
                Duration.ofSeconds(downloadTtlSeconds),
                maxCsvBytes,
                maxActiveJobs,
                maxOutboxBacklog,
                importBatchSize,
                Duration.ofSeconds(Math.max(1L, leaseSeconds)),
                Duration.ofMillis(Math.max(25L, heartbeatIntervalMs)),
                maxAttempts,
                retryBackoffMs,
                clock != null ? clock : Clock.systemUTC()
        );
    }

    @Bean
    ExpiredJobLeaseRecoveryScheduler expiredJobLeaseRecoveryScheduler(
            BackgroundJobService jobService,
            @Value("${app.jobs.recovery-enabled:true}") boolean recoveryEnabled,
            @Value("${app.jobs.worker-enabled:true}") boolean workerEnabled
    ) {
        return new ExpiredJobLeaseRecoveryScheduler(jobService, recoveryEnabled && workerEnabled);
    }

    static final class ExpiredJobLeaseRecoveryScheduler {
        private final BackgroundJobService jobService;
        private final boolean enabled;

        ExpiredJobLeaseRecoveryScheduler(BackgroundJobService jobService, boolean enabled) {
            this.jobService = jobService;
            this.enabled = enabled;
        }

        @Scheduled(fixedDelayString = "${app.jobs.recovery-sweep-interval-ms:5000}")
        public void sweepExpiredRunningJobs() {
            if (!enabled) {
                return;
            }
            try {
                jobService.recoverExpiredRunningJobs(20);
            } catch (RuntimeException ignored) {
                // Retry on next scheduled sweep
            }
        }
    }
}
