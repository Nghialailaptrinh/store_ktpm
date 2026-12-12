package vn.edu.sales.application.pipeline;

import vn.edu.sales.application.port.out.ProductImportBatchPort;
import vn.edu.sales.application.port.out.ProductImportBatchPort.NormalizedImportProduct;
import vn.edu.sales.domain.model.ImportRowError;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Filter 4 (Detect Duplicates):
 * - Rejects duplicate SKUs within the same CSV stream (`seenInCurrentFile`).
 * - Skips rows already committed by an earlier attempt of the SAME `jobId` (idempotent worker retry).
 * - Rejects SKUs that already exist in the database using ONE batched query per chunk (zero N+1 queries).
 */
public final class BatchDuplicateFilter {
    private final Set<String> seenInCurrentFile = new HashSet<>();

    public DuplicateFilterResult filterBatch(
            String jobId,
            List<NormalizedImportProduct> normalizedRows,
            ProductImportBatchPort batchPort
    ) {
        if (normalizedRows.isEmpty()) {
            return new DuplicateFilterResult(List.of(), List.of(), 0);
        }
        List<NormalizedImportProduct> fileUnique = new ArrayList<>(normalizedRows.size());
        List<ImportRowError> errors = new ArrayList<>();

        for (NormalizedImportProduct row : normalizedRows) {
            if (!seenInCurrentFile.add(row.sku())) {
                errors.add(new ImportRowError(
                        null,
                        jobId,
                        row.lineNumber(),
                        row.sku(),
                        "DUPLICATE_SKU_IN_FILE",
                        "SKU bị trùng lặp trong cùng tệp CSV: " + row.sku(),
                        Instant.now()
                ));
            } else {
                fileUnique.add(row);
            }
        }

        if (fileUnique.isEmpty()) {
            return new DuplicateFilterResult(List.of(), errors, 0);
        }

        List<String> candidateSkus = fileUnique.stream().map(NormalizedImportProduct::sku).toList();
        Set<String> alreadyImportedByThisJob = batchPort.findSkusAlreadyImportedByJob(jobId, candidateSkus);
        Set<String> existingInDb = batchPort.findExistingSkus(candidateSkus);

        List<NormalizedImportProduct> readyToInsert = new ArrayList<>(fileUnique.size());
        int idempotentSkipped = 0;

        for (NormalizedImportProduct row : fileUnique) {
            if (alreadyImportedByThisJob.contains(row.sku())) {
                idempotentSkipped++;
                continue;
            }
            if (existingInDb.contains(row.sku())) {
                errors.add(new ImportRowError(
                        null,
                        jobId,
                        row.lineNumber(),
                        row.sku(),
                        "DUPLICATE_SKU_IN_DB",
                        "SKU đã tồn tại trong cơ sở dữ liệu: " + row.sku(),
                        Instant.now()
                ));
                continue;
            }
            readyToInsert.add(row);
        }

        return new DuplicateFilterResult(readyToInsert, errors, idempotentSkipped);
    }

    public record DuplicateFilterResult(
            List<NormalizedImportProduct> toInsert,
            List<ImportRowError> errors,
            int alreadyImportedBySameJobCount
    ) {}
}
