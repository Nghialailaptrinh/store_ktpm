package vn.edu.sales.application.pipeline;

import vn.edu.sales.application.port.out.ProductImportBatchPort.NormalizedImportProduct;

import java.math.RoundingMode;
import java.util.Locale;

/**
 * Filter 3 (Normalize): Canonicalizes SKU to uppercase Locale.ROOT, trims text boundaries,
 * and normalizes monetary scale without losing meaningful content.
 */
public final class ProductNormalizeFilter {

    public NormalizedImportProduct normalize(ProductValidateFilter.ValidatedProductRow row) {
        String normalizedSku = row.rawSku().trim().toUpperCase(Locale.ROOT);
        String normalizedName = row.rawName().trim();
        String normalizedDesc = row.rawDescription() == null ? "" : row.rawDescription().trim();
        return new NormalizedImportProduct(
                row.lineNumber(),
                normalizedSku,
                normalizedName,
                normalizedDesc,
                row.price().setScale(2, RoundingMode.UNNECESSARY),
                row.stockQuantity(),
                row.status()
        );
    }
}
