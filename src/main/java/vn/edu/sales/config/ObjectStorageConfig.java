package vn.edu.sales.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ProductImageStore;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.ProductImageService;
import vn.edu.sales.infrastructure.storage.ExpiredUploadCleanupJob;
import vn.edu.sales.infrastructure.storage.InMemoryObjectStorageAdapter;
import vn.edu.sales.infrastructure.storage.MinioObjectStorageAdapter;

import java.time.Duration;

@Configuration
@EnableScheduling
public class ObjectStorageConfig {

    @Bean
    ObjectStoragePort objectStoragePort(
            @Value("${app.storage.mode:memory}") String mode,
            @Value("${app.storage.internal-endpoint:http://127.0.0.1:19000}") String internalEndpoint,
            @Value("${app.storage.public-endpoint:http://127.0.0.1:19000}") String publicEndpoint,
            @Value("${app.storage.access-key:}") String accessKey,
            @Value("${app.storage.secret-key:}") String secretKey,
            @Value("${app.storage.region:us-east-1}") String region,
            @Value("${app.storage.connect-timeout-ms:3000}") long connectTimeoutMs,
            @Value("${app.storage.request-timeout-ms:10000}") long requestTimeoutMs
    ) {
        if ("s3".equalsIgnoreCase(mode)) {
            return new MinioObjectStorageAdapter(
                    internalEndpoint,
                    publicEndpoint,
                    accessKey,
                    secretKey,
                    region,
                    Duration.ofMillis(connectTimeoutMs),
                    Duration.ofMillis(requestTimeoutMs)
            );
        }
        return new InMemoryObjectStorageAdapter(publicEndpoint);
    }

    @Bean
    ProductImageService productImageService(
            ProductImageStore imageStore,
            ObjectStoragePort storage,
            ProductRepository products,
            UserRepository users,
            TransactionRunner transactions,
            ProductReadCache productCache,
            DomainEventOutboxPort outbox,
            @Value("${app.storage.staging-bucket:store-staging}") String stagingBucket,
            @Value("${app.storage.verified-bucket:store-media}") String verifiedBucket,
            @Value("${app.storage.upload-url-ttl-seconds:300}") long uploadTtlSeconds,
            @Value("${app.storage.download-url-ttl-seconds:1800}") long downloadTtlSeconds,
            @Value("${app.storage.max-image-bytes:5242880}") long maxImageBytes,
            @Value("${app.storage.benchmark-multipart-enabled:false}") boolean benchmarkMultipartEnabled
    ) {
        ProductImageService svc = new ProductImageService(
                imageStore,
                storage,
                products,
                users,
                transactions,
                productCache,
                stagingBucket,
                verifiedBucket,
                Duration.ofSeconds(uploadTtlSeconds),
                Duration.ofSeconds(downloadTtlSeconds),
                maxImageBytes,
                benchmarkMultipartEnabled
        );
        svc.setOutbox(outbox);
        return svc;
    }

    @Bean
    @ConditionalOnProperty(name = "app.storage.cleanup-enabled", havingValue = "true", matchIfMissing = true)
    ExpiredUploadCleanupJob expiredUploadCleanupJob(
            ProductImageService productImageService,
            @Value("${app.storage.cleanup-batch-size:50}") int batchSize
    ) {
        return new ExpiredUploadCleanupJob(productImageService, batchSize);
    }
}
