package vn.edu.sales.application.pipeline;

import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.ProductImportBatchPort;
import vn.edu.sales.application.port.out.ProductImportBatchPort.NormalizedImportProduct;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.domain.exception.LostJobOwnershipException;
import vn.edu.sales.domain.model.ImportRowError;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * Pipes and Filters orchestrator for CSV Product Import (Phase 3.4 & Hardening F01):
 *   InputStream -> CsvParseFilter -> ProductValidateFilter -> ProductNormalizeFilter
 *               -> Fenced Chunk Transaction (verifyActiveClaimForUpdate -> BatchDuplicateFilter
 *                  -> Batch Persistence + OPENING_BALANCE Inventory Movements
 *                  -> Line-Range Row Error Replacement -> Fenced Progress + Lease Renewal)
 *               -> CSV Result Report Builder.
 *
 * Policy: Explicit {@code BATCH_PARTIAL_SUCCESS} with idempotent replay recovery keyed by {@code (job_id, sku)}
 * in {@code import_job_committed_skus} and line-range replacement in {@code import_job_row_errors}.
 */
public final class ProductImportPipeline {
    private static final int MAX_REPORT_INLINE_ERRORS = 2000;

    private final ProductImportBatchPort batchPort;
    private final BackgroundJobStore jobStore;
    private final ProductReadCache productCache;
    private final TransactionRunner transactions;
    private final Clock clock;
    private final Duration leaseDuration;
    private final int batchSize;
    private final IntConsumer afterChunkCommitHook;

    public ProductImportPipeline(
            ProductImportBatchPort batchPort,
            BackgroundJobStore jobStore,
            ProductReadCache productCache,
            int batchSize
    ) {
        this(batchPort, jobStore, productCache, null, Clock.systemUTC(), Duration.ofSeconds(30), batchSize, null);
    }

    public ProductImportPipeline(
            ProductImportBatchPort batchPort,
            BackgroundJobStore jobStore,
            ProductReadCache productCache,
            TransactionRunner transactions,
            Clock clock,
            Duration leaseDuration,
            int batchSize
    ) {
        this(batchPort, jobStore, productCache, transactions, clock, leaseDuration, batchSize, null);
    }

    public ProductImportPipeline(
            ProductImportBatchPort batchPort,
            BackgroundJobStore jobStore,
            ProductReadCache productCache,
            TransactionRunner transactions,
            Clock clock,
            Duration leaseDuration,
            int batchSize,
            IntConsumer afterChunkCommitHook
    ) {
        this.batchPort = batchPort;
        this.jobStore = jobStore;
        this.productCache = productCache;
        this.transactions = transactions;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.leaseDuration = leaseDuration != null ? leaseDuration : Duration.ofSeconds(30);
        this.batchSize = Math.max(1, batchSize);
        this.afterChunkCommitHook = afterChunkCommitHook;
    }

    public PipelineExecutionResult execute(
            String jobId,
            Long ownerUserId,
            InputStream csvStream,
            boolean rowByRowMode
    ) throws IOException {
        return execute(jobId, null, ownerUserId, csvStream, rowByRowMode);
    }

    public PipelineExecutionResult execute(
            String jobId,
            String claimToken,
            Long ownerUserId,
            InputStream csvStream,
            boolean rowByRowMode
    ) throws IOException {
        ProductValidateFilter validator = new ProductValidateFilter();
        ProductNormalizeFilter normalizer = new ProductNormalizeFilter();
        BatchDuplicateFilter duplicateFilter = new BatchDuplicateFilter();

        int totalRows = 0;
        int succeededRows = 0;
        int failedRows = 0;
        int chunkIndex = 0;
        int lastMaxLine = 1;
        List<ImportRowError> reportSampleErrors = new ArrayList<>();

        int effectiveChunkSize = rowByRowMode ? 1 : batchSize;
        boolean fencedTransactional = transactions != null && claimToken != null && !claimToken.isBlank();

        try (CsvParseFilter parser = new CsvParseFilter(csvStream)) {
            parser.verifyHeader();
            while (true) {
                List<CsvParseFilter.RawCsvRow> rawChunk = parser.readNextBatch(effectiveChunkSize);
                if (rawChunk.isEmpty()) {
                    break;
                }
                chunkIndex++;
                int chunkRowCount = rawChunk.size();
                int minLine = rawChunk.get(0).lineNumber();
                int maxLine = rawChunk.get(chunkRowCount - 1).lineNumber();
                lastMaxLine = Math.max(lastMaxLine, maxLine);

                List<NormalizedImportProduct> normalizedBatch = new ArrayList<>(chunkRowCount);
                List<ImportRowError> parseAndValidationErrors = new ArrayList<>();

                for (CsvParseFilter.RawCsvRow rawRow : rawChunk) {
                    ProductValidateFilter.ValidationOutcome outcome = validator.validate(jobId, rawRow);
                    if (outcome.error() != null) {
                        parseAndValidationErrors.add(outcome.error());
                    } else {
                        normalizedBatch.add(normalizer.normalize(outcome.validRow()));
                    }
                }

                final int prevTotal = totalRows;
                final int prevSucceeded = succeededRows;
                final int prevFailed = failedRows;

                ChunkCommitSummary summary;
                if (fencedTransactional) {
                    summary = transactions.execute(() -> {
                        jobStore.verifyActiveClaimForUpdate(jobId, claimToken);
                        return persistChunk(
                                jobId,
                                claimToken,
                                ownerUserId,
                                rowByRowMode,
                                duplicateFilter,
                                normalizedBatch,
                                parseAndValidationErrors,
                                minLine,
                                maxLine,
                                prevTotal + chunkRowCount,
                                prevSucceeded,
                                prevFailed,
                                true
                        );
                    });
                } else {
                    summary = persistChunk(
                            jobId,
                            claimToken,
                            ownerUserId,
                            rowByRowMode,
                            duplicateFilter,
                            normalizedBatch,
                            parseAndValidationErrors,
                            minLine,
                            maxLine,
                            prevTotal + chunkRowCount,
                            prevSucceeded,
                            prevFailed,
                            false
                    );
                }

                totalRows = summary.newTotalRows();
                succeededRows = summary.newSucceededRows();
                failedRows = summary.newFailedRows();
                for (ImportRowError err : summary.chunkErrors()) {
                    if (reportSampleErrors.size() < MAX_REPORT_INLINE_ERRORS) {
                        reportSampleErrors.add(err);
                    }
                }

                if (afterChunkCommitHook != null) {
                    afterChunkCommitHook.accept(chunkIndex);
                }
            }
        }

        if (fencedTransactional) {
            final int finalMaxLine = lastMaxLine;
            transactions.execute(() -> {
                jobStore.verifyActiveClaimForUpdate(jobId, claimToken);
                jobStore.deleteRowErrorsAfterLine(jobId, finalMaxLine);
                return null;
            });
        }

        if (succeededRows > 0 && productCache != null) {
            productCache.clear();
        }

        String reportCsv = buildAuditReportCsv(jobId, totalRows, succeededRows, failedRows, reportSampleErrors);
        return new PipelineExecutionResult(totalRows, succeededRows, failedRows, reportCsv);
    }

    private ChunkCommitSummary persistChunk(
            String jobId,
            String claimToken,
            Long ownerUserId,
            boolean rowByRowMode,
            BatchDuplicateFilter duplicateFilter,
            List<NormalizedImportProduct> normalizedBatch,
            List<ImportRowError> parseAndValidationErrors,
            int minLine,
            int maxLine,
            int newTotalRows,
            int prevSucceededRows,
            int prevFailedRows,
            boolean fenced
    ) {
        List<ImportRowError> chunkErrors = new ArrayList<>(parseAndValidationErrors);
        BatchDuplicateFilter.DuplicateFilterResult dupRes =
                duplicateFilter.filterBatch(jobId, normalizedBatch, batchPort);
        chunkErrors.addAll(dupRes.errors());
        int chunkSucceeded = dupRes.alreadyImportedBySameJobCount();
        Instant now = Instant.now(clock);

        if (!dupRes.toInsert().isEmpty()) {
            if (rowByRowMode) {
                for (NormalizedImportProduct single : dupRes.toInsert()) {
                    if (batchPort.insertSingleRowWithOpeningMovement(jobId, ownerUserId, single)) {
                        chunkSucceeded++;
                    } else {
                        chunkErrors.add(new ImportRowError(
                                null, jobId, single.lineNumber(), single.sku(),
                                "CONCURRENT_DUPLICATE_SKU",
                                "SKU vừa được tạo đồng thời: " + single.sku(),
                                now
                        ));
                    }
                }
            } else {
                Set<String> inserted = batchPort.insertBatchWithOpeningMovements(
                        jobId, ownerUserId, dupRes.toInsert()
                );
                for (NormalizedImportProduct candidate : dupRes.toInsert()) {
                    if (inserted.contains(candidate.sku())) {
                        chunkSucceeded++;
                    } else {
                        chunkErrors.add(new ImportRowError(
                                null, jobId, candidate.lineNumber(), candidate.sku(),
                                "CONCURRENT_DUPLICATE_SKU",
                                "SKU vừa được tạo đồng thời: " + candidate.sku(),
                                now
                        ));
                    }
                }
            }
        }

        int newSucceeded = prevSucceededRows + chunkSucceeded;
        int newFailed = prevFailedRows + chunkErrors.size();

        jobStore.replaceRowErrorsInLineRange(jobId, minLine, maxLine, chunkErrors);

        if (fenced) {
            boolean ok = jobStore.updateProgress(
                    jobId,
                    claimToken,
                    newTotalRows,
                    newTotalRows,
                    newSucceeded,
                    newFailed,
                    now,
                    now.plus(leaseDuration)
            );
            if (!ok) {
                throw new LostJobOwnershipException("Mất quyền sở hữu job " + jobId + " khi ghi tiến độ batch");
            }
        }

        return new ChunkCommitSummary(newTotalRows, newSucceeded, newFailed, chunkErrors);
    }

    private static String buildAuditReportCsv(
            String jobId,
            int totalRows,
            int succeededRows,
            int failedRows,
            List<ImportRowError> errors
    ) {
        StringBuilder sb = new StringBuilder(512 + errors.size() * 96);
        sb.append("jobId,policy,totalRows,succeededRows,failedRows\n");
        sb.append(csvEscape(jobId)).append(",BATCH_PARTIAL_SUCCESS,")
                .append(totalRows).append(',').append(succeededRows).append(',').append(failedRows).append("\n\n");
        sb.append("lineNumber,rawSku,errorCode,errorMessage\n");
        for (ImportRowError e : errors) {
            sb.append(e.lineNumber()).append(',')
                    .append(csvEscape(e.rawSku())).append(',')
                    .append(csvEscape(e.errorCode())).append(',')
                    .append(csvEscape(e.errorMessage())).append('\n');
        }
        return sb.toString();
    }

    private static String csvEscape(String val) {
        if (val == null) {
            return "";
        }
        if (val.contains(",") || val.contains("\"") || val.contains("\n") || val.contains("\r")) {
            return "\"" + val.replace("\"", "\"\"") + "\"";
        }
        return val;
    }

    private record ChunkCommitSummary(
            int newTotalRows,
            int newSucceededRows,
            int newFailedRows,
            List<ImportRowError> chunkErrors
    ) {}

    public record PipelineExecutionResult(
            int totalRows,
            int succeededRows,
            int failedRows,
            String reportCsv
    ) {}
}
