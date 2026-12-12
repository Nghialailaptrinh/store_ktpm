package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.ProductStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

public interface ProductImportBatchPort {

    Set<String> findExistingSkus(List<String> normalizedSkus);

    Set<String> findSkusAlreadyImportedByJob(String jobId, List<String> normalizedSkus);

    /**
     * Batch inserts products and corresponding OPENING_BALANCE inventory movements in one DB transaction.
     *
     * @return set of SKUs actually inserted (excluding any concurrent unique-constraint race losers).
     */
    Set<String> insertBatchWithOpeningMovements(String jobId, Long actorUserId, List<NormalizedImportProduct> batch);

    boolean insertSingleRowWithOpeningMovement(String jobId, Long actorUserId, NormalizedImportProduct item);

    record NormalizedImportProduct(
            int lineNumber,
            String sku,
            String name,
            String description,
            BigDecimal price,
            int stockQuantity,
            ProductStatus status
    ) {}
}
