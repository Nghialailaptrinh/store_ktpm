package vn.edu.sales.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.JobWorkQueuePort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ProductImportBatchPort;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.ReportDataReadPort;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.BackgroundJobService;
import vn.edu.sales.application.service.NotificationService;
import vn.edu.sales.infrastructure.messaging.RabbitJobWorkerCoordinator;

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
            @Value("${app.jobs.max-attempts:2}") int maxAttempts,
            @Value("${app.messaging.confirm-timeout-ms:5000}") long confirmTimeoutMs,
            @Value("${app.jobs.simulated-work-delay-ms:0}") long simulatedWorkDelayMs,
            @Value("${app.messaging.host:127.0.0.1}") String host,
            @Value("${app.messaging.port:5672}") int port,
            @Value("${app.messaging.username:guest}") String username,
            @Value("${app.messaging.password:guest}") String password,
            @Value("${app.messaging.virtual-host:/}") String virtualHost,
            ObjectMapper objectMapper,
            ObjectProvider<BackgroundJobService> jobServiceProvider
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
        return new RabbitJobWorkerCoordinator(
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
                jobServiceProvider::getObject
        );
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
            @Value("${app.storage.staging-bucket:store-staging}") String stagingBucket,
            @Value("${app.storage.verified-bucket:store-media}") String verifiedBucket,
            @Value("${app.storage.upload-url-ttl-seconds:300}") long uploadTtlSeconds,
            @Value("${app.storage.download-url-ttl-seconds:1800}") long downloadTtlSeconds,
            @Value("${app.jobs.max-csv-bytes:15728640}") long maxCsvBytes,
            @Value("${app.jobs.max-active-jobs:500}") int maxActiveJobs,
            @Value("${app.jobs.import-batch-size:100}") int importBatchSize,
            @Autowired(required = false) DomainEventOutboxPort outbox
    ) {
        BackgroundJobService svc = new BackgroundJobService(
                jobStore,
                workQueue,
                storage,
                importBatchPort,
                reportReadPort,
                notifications,
                users,
                transactions,
                productCache,
                stagingBucket,
                verifiedBucket,
                Duration.ofSeconds(uploadTtlSeconds),
                Duration.ofSeconds(downloadTtlSeconds),
                maxCsvBytes,
                maxActiveJobs,
                importBatchSize
        );
        svc.setOutbox(outbox);
        return svc;
    }
}
