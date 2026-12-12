package vn.edu.sales.infrastructure.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import vn.edu.sales.application.service.ProductImageService;

public class ExpiredUploadCleanupJob {
    private static final Logger log = LoggerFactory.getLogger(ExpiredUploadCleanupJob.class);

    private final ProductImageService productImageService;
    private final int batchSize;

    public ExpiredUploadCleanupJob(ProductImageService productImageService, int batchSize) {
        this.productImageService = productImageService;
        this.batchSize = Math.max(1, batchSize);
    }

    @Scheduled(fixedDelayString = "${app.storage.cleanup-interval-ms:60000}", initialDelayString = "${app.storage.cleanup-initial-delay-ms:30000}")
    public void sweepExpiredUploads() {
        try {
            int cleaned = productImageService.cleanupExpiredUploads(batchSize);
            if (cleaned > 0) {
                log.info("Cleaned up {} expired Valet Key upload session(s)", cleaned);
            }
        } catch (RuntimeException ex) {
            log.warn("Expired upload cleanup skipped: {}", ex.getMessage());
        }
    }
}
