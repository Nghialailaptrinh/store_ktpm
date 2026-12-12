package vn.edu.sales.application.pipeline;

import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.application.port.out.ProductImportBatchPort;
import vn.edu.sales.application.port.out.ProductImportBatchPort.NormalizedImportProduct;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.domain.model.ImportRowError;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Pipes and Filters orchestrator for CSV Product Import (Phase 3.4):
 *   InputStream -> CsvParseFilter -> ProductValidateFilter -> ProductNormalizeFilter
 *               -> BatchDuplicateFilter -> Batch Persistence (+ OPENING_BALANCE Inventory Movements)
 *               -> CSV Result Report Builder.
 *
 * Policy: Explicit `BATCH_PARTIAL_SUCCESS` (valid rows commit in bounded batches; invalid/duplicate rows
 * are recorded in `import_job_row_errors` and in the downloadable CSV audit report without overwriting
 * existing products; retries of the same `jobId` skip rows already committed by that job).
 */
public final class ProductImportPipeline {
    private static final int MAX_REPORT_INLINE_ERRORS = 2000;

    private final ProductImportBatchPort batchPort;
    private final BackgroundJobStore jobStore;
    private final ProductReadCache productCache;
    private final int batchSize;

    public ProductImportPipeline(
            ProductImportBatchPort batchPort,
            BackgroundJobStore jobStore,
            ProductReadCache productCache,
            int batchSize
    ) {
        this.batchPort = batchPort;
        this.jobStore = jobStore;
        this.productCache = productCache;
        this.batchSize = Math.max(1, batchSize);
    }

    public PipelineExecutionResult execute(
            String jobId,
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
        List<ImportRowError> reportSampleErrors = new ArrayList<>();

        int effectiveChunkSize = rowByRowMode ? 1 : batchSize;

        try (CsvParseFilter parser = new CsvParseFilter(csvStream)) {
            parser.verifyHeader();
            while (true) {
                List<CsvParseFilter.RawCsvRow> rawChunk = parser.readNextBatch(effectiveChunkSize);
                if (rawChunk.isEmpty()) {
                    break;
                }
                totalRows += rawChunk.size();

                List<NormalizedImportProduct> normalizedBatch = new ArrayList<>(rawChunk.size());
                List<ImportRowError> chunkErrors = new ArrayList<>();

                for (CsvParseFilter.RawCsvRow rawRow : rawChunk) {
                    ProductValidateFilter.ValidationOutcome outcome = validator.validate(jobId, rawRow);
                    if (outcome.error() != null) {
                        chunkErrors.add(outcome.error());
                    } else {
                        normalizedBatch.add(normalizer.normalize(outcome.validRow()));
                    }
                }

                BatchDuplicateFilter.DuplicateFilterResult dupRes =
                        duplicateFilter.filterBatch(jobId, normalizedBatch, batchPort);
                chunkErrors.addAll(dupRes.errors());
                succeededRows += dupRes.alreadyImportedBySameJobCount();

                if (!dupRes.toInsert().isEmpty()) {
                    if (rowByRowMode) {
                        for (NormalizedImportProduct single : dupRes.toInsert()) {
                            if (batchPort.insertSingleRowWithOpeningMovement(jobId, ownerUserId, single)) {
                                succeededRows++;
                            } else {
                                chunkErrors.add(new ImportRowError(
                                        null, jobId, single.lineNumber(), single.sku(),
                                        "CONCURRENT_DUPLICATE_SKU",
                                        "SKU vừa được tạo đồng thời: " + single.sku(),
                                        Instant.now()
                                ));
                            }
                        }
                    } else {
                        Set<String> inserted = batchPort.insertBatchWithOpeningMovements(
                                jobId, ownerUserId, dupRes.toInsert()
                        );
                        for (NormalizedImportProduct candidate : dupRes.toInsert()) {
                            if (inserted.contains(candidate.sku())) {
                                succeededRows++;
                            } else {
                                chunkErrors.add(new ImportRowError(
                                        null, jobId, candidate.lineNumber(), candidate.sku(),
                                        "CONCURRENT_DUPLICATE_SKU",
                                        "SKU vừa được tạo đồng thời: " + candidate.sku(),
                                        Instant.now()
                                ));
                            }
                        }
                    }
                }

                if (!chunkErrors.isEmpty()) {
                    failedRows += chunkErrors.size();
                    jobStore.insertRowErrorsBatch(chunkErrors);
                    for (ImportRowError err : chunkErrors) {
                        if (reportSampleErrors.size() < MAX_REPORT_INLINE_ERRORS) {
                            reportSampleErrors.add(err);
                        }
                    }
                }

                jobStore.updateProgress(jobId, totalRows, totalRows, succeededRows, failedRows);
            }
        }

        if (succeededRows > 0 && productCache != null) {
            productCache.clear();
        }

        String reportCsv = buildAuditReportCsv(jobId, totalRows, succeededRows, failedRows, reportSampleErrors);
        return new PipelineExecutionResult(totalRows, succeededRows, failedRows, reportCsv);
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

    public record PipelineExecutionResult(
            int totalRows,
            int succeededRows,
            int failedRows,
            String reportCsv
    ) {}
}
