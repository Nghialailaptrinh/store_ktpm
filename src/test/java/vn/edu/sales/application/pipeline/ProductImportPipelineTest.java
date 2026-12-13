package vn.edu.sales.application.pipeline;

import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.ProductImportBatchPort;
import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.ImportRowError;
import vn.edu.sales.domain.model.ProductStatus;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductImportPipelineTest {

    @Test
    void parsesBomQuotedCommasValidatesNormalizesDeduplicatesAndHandlesIdempotentWorkerRetry() throws Exception {
        InMemoryBatchPort batchPort = new InMemoryBatchPort();
        batchPort.seedExistingSku("EXISTING-SKU-01");
        InMemoryJobStore jobStore = new InMemoryJobStore();

        String csv = "\uFEFFsku,name,description,price,stockQuantity,status\n"
                + "  kb-pro-01 , \"Bàn phím cơ, TKL\" , \"Switch \"\"Red\"\" êm\" , 1250000.50 , 15 , active \n"
                + "kb-pro-01,Trùng trong file,Desc,500000,10,ACTIVE\n"
                + "existing-sku-01,Trùng trong DB,Desc,500000,10,ACTIVE\n"
                + "BAD SKU!,Tên hợp lệ,Desc,100000,5,ACTIVE\n"
                + "ZERO-STOCK-01,Sản phẩm hết hàng,Desc,99000,0,INACTIVE\n"
                + "NEG-PRICE-01,Giá âm,Desc,-50,10,ACTIVE\n"
                + "NEG-STOCK-01,Kho âm,Desc,150000,-3,ACTIVE\n"
                + "BAD-STATUS-01,Sai trạng thái,Desc,150000,4,ARCHIVED\n";

        ProductImportPipeline pipeline = new ProductImportPipeline(batchPort, jobStore, null, 3);
        ProductImportPipeline.PipelineExecutionResult firstRun = pipeline.execute(
                "job-pipe-1",
                1L,
                new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)),
                false
        );

        assertThat(firstRun.totalRows()).isEqualTo(8);
        assertThat(firstRun.succeededRows()).isEqualTo(2);
        assertThat(firstRun.failedRows()).isEqualTo(6);

        assertThat(batchPort.savedProducts).containsKeys("KB-PRO-01", "ZERO-STOCK-01");
        ProductImportBatchPort.NormalizedImportProduct kb = batchPort.savedProducts.get("KB-PRO-01");
        assertThat(kb.name()).isEqualTo("Bàn phím cơ, TKL");
        assertThat(kb.description()).isEqualTo("Switch \"Red\" êm");
        assertThat(kb.price()).isEqualByComparingTo(new BigDecimal("1250000.50"));
        assertThat(kb.stockQuantity()).isEqualTo(15);
        assertThat(kb.status()).isEqualTo(ProductStatus.ACTIVE);

        ProductImportBatchPort.NormalizedImportProduct zero = batchPort.savedProducts.get("ZERO-STOCK-01");
        assertThat(zero.stockQuantity()).isZero();
        assertThat(zero.status()).isEqualTo(ProductStatus.INACTIVE);

        assertThat(jobStore.recordedErrors).extracting(ImportRowError::errorCode).containsExactlyInAnyOrder(
                "DUPLICATE_SKU_IN_FILE",
                "DUPLICATE_SKU_IN_DB",
                "INVALID_SKU",
                "INVALID_PRICE",
                "NEGATIVE_STOCK",
                "INVALID_STATUS"
        );
        assertThat(firstRun.reportCsv()).contains("BATCH_PARTIAL_SUCCESS,8,2,6");

        // Simulate worker crash recovery / retry of the SAME job-pipe-1 (including ZERO-STOCK-01!)
        jobStore.recordedErrors.clear();
        ProductImportPipeline.PipelineExecutionResult retryRun = pipeline.execute(
                "job-pipe-1",
                1L,
                new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)),
                false
        );
        assertThat(retryRun.totalRows()).isEqualTo(8);
        assertThat(retryRun.succeededRows()).isEqualTo(2);
        assertThat(retryRun.failedRows()).isEqualTo(6);
        assertThat(batchPort.savedProducts).hasSize(2);
    }

    @Test
    void rejectsMalformedHeaderBeforePersistingAnything() {
        String badHeaderCsv = "wrongCol,name,description,price,stockQuantity\nSKU-1,Item,Desc,1000,5\n";
        ProductImportPipeline pipeline = new ProductImportPipeline(new InMemoryBatchPort(), new InMemoryJobStore(), null, 10);
        assertThatThrownBy(() -> pipeline.execute(
                "job-bad-hdr",
                1L,
                new ByteArrayInputStream(badHeaderCsv.getBytes(StandardCharsets.UTF_8)),
                false
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sku");
    }

    private static final class InMemoryBatchPort implements ProductImportBatchPort {
        final Set<String> existingSkus = new HashSet<>();
        final Map<String, Set<String>> jobCommitted = new HashMap<>();
        final Map<String, NormalizedImportProduct> savedProducts = new HashMap<>();

        void seedExistingSku(String sku) {
            existingSkus.add(sku);
        }

        @Override
        public Set<String> findExistingSkus(List<String> normalizedSkus) {
            Set<String> out = new HashSet<>();
            for (String s : normalizedSkus) {
                if (existingSkus.contains(s)) {
                    out.add(s);
                }
            }
            return out;
        }

        @Override
        public Set<String> findSkusAlreadyImportedByJob(String jobId, List<String> normalizedSkus) {
            Set<String> committed = jobCommitted.getOrDefault(jobId, Set.of());
            Set<String> out = new HashSet<>();
            for (String s : normalizedSkus) {
                if (committed.contains(s)) {
                    out.add(s);
                }
            }
            return out;
        }

        @Override
        public Set<String> insertBatchWithOpeningMovements(String jobId, Long actorUserId, List<NormalizedImportProduct> batch) {
            Set<String> inserted = new HashSet<>();
            for (NormalizedImportProduct p : batch) {
                if (existingSkus.add(p.sku())) {
                    savedProducts.put(p.sku(), p);
                    jobCommitted.computeIfAbsent(jobId, k -> new HashSet<>()).add(p.sku());
                    inserted.add(p.sku());
                }
            }
            return inserted;
        }

        @Override
        public boolean insertSingleRowWithOpeningMovement(String jobId, Long actorUserId, NormalizedImportProduct item) {
            return !insertBatchWithOpeningMovements(jobId, actorUserId, List.of(item)).isEmpty();
        }
    }

    private static final class InMemoryJobStore implements BackgroundJobStore {
        final List<ImportRowError> recordedErrors = new ArrayList<>();

        @Override public void insert(BackgroundJob job) {}
        @Override public Optional<BackgroundJob> findById(String jobId) { return Optional.empty(); }
        @Override public List<BackgroundJob> findRecent(int page, int size) { return List.of(); }
        @Override public long countAll() { return 0; }
        @Override public long countActiveJobs() { return 0; }
        @Override public Optional<Instant> findOldestQueuedCreatedAt() { return Optional.empty(); }
        @Override public ClaimAttemptResult tryClaimForExecution(String jobId, String workerId, Instant now, java.time.Duration leaseDuration) {
            return new ClaimAttemptResult(ClaimStatus.CLAIMED, "mem-token", null);
        }
        @Override public void verifyActiveClaimForUpdate(String jobId, String claimToken) {}
        @Override public boolean renewLease(String jobId, String claimToken, Instant heartbeatAt, Instant newLeaseExpiresAt) { return true; }
        @Override public boolean updateProgress(String jobId, String claimToken, int total, int processed, int succeeded, int failed, Instant hb, Instant exp) { return true; }
        @Override public boolean markSucceeded(String jobId, String claimToken, int t, int p, int s, int f, String key, Instant at) { return true; }
        @Override public boolean releaseForRetry(String jobId, String claimToken, String err, Instant nextAt) { return true; }
        @Override public boolean markFailed(String jobId, String claimToken, String err, Instant at) { return true; }
        @Override public boolean tryCancelQueued(String jobId, Instant at) { return false; }
        @Override public boolean failQueuedDispatchExhausted(String jobId, String err, Instant at) { return false; }
        @Override public List<BackgroundJob> findExpiredRunningJobsForUpdate(Instant now, int limit) { return List.of(); }
        @Override public List<BackgroundJob> claimDueRetries(Instant now, int limit) { return List.of(); }
        @Override public boolean recoverExpiredRunningJobToQueued(String jobId, String token, String err, Instant now) { return false; }
        @Override public boolean failExpiredRunningJobExhausted(String jobId, String token, String err, Instant at) { return false; }
        @Override public void replaceRowErrorsInLineRange(String jobId, int minLine, int maxLine, List<ImportRowError> errors) {
            recordedErrors.removeIf(e -> e.lineNumber() >= minLine && e.lineNumber() <= maxLine);
            recordedErrors.addAll(errors);
        }
        @Override public void deleteRowErrorsAfterLine(String jobId, int maxLine) {
            recordedErrors.removeIf(e -> e.lineNumber() > maxLine);
        }
        @Override public void deleteRowErrorsByJobId(String jobId) { recordedErrors.clear(); }
        @Override public void insertRowErrorsBatch(List<ImportRowError> errors) { recordedErrors.addAll(errors); }
        @Override public List<ImportRowError> findRowErrors(String jobId, int page, int size) { return recordedErrors; }
        @Override public long countRowErrors(String jobId) { return recordedErrors.size(); }
    }
}
