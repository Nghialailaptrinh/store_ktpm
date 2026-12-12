package vn.edu.sales.application.pipeline;

import vn.edu.sales.domain.model.ImportRowError;
import vn.edu.sales.domain.model.ProductStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Filter 2 (Validate): Pure row-level domain validation before normalization & DB persistence.
 */
public final class ProductValidateFilter {
    private static final Pattern SKU_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final BigDecimal MAX_PRICE = new BigDecimal("9999999999999.99");

    public ValidationOutcome validate(String jobId, CsvParseFilter.RawCsvRow raw) {
        String rawSku = raw.sku() == null ? "" : raw.sku().trim();
        if (raw.columnCount() < 5 || raw.columnCount() > 6) {
            return fail(jobId, raw.lineNumber(), rawSku, "INVALID_COLUMN_COUNT",
                    "Số cột không hợp lệ (" + raw.columnCount() + "), yêu cầu 5 hoặc 6 cột");
        }
        if (rawSku.isEmpty() || !SKU_PATTERN.matcher(rawSku).matches()) {
            return fail(jobId, raw.lineNumber(), rawSku, "INVALID_SKU",
                    "SKU phải dài 1-64 ký tự và chỉ gồm chữ, số, dấu chấm, gạch ngang hoặc gạch dưới");
        }

        String rawName = raw.name() == null ? "" : raw.name().trim();
        if (rawName.isEmpty() || rawName.length() > 160) {
            return fail(jobId, raw.lineNumber(), rawSku, "INVALID_NAME",
                    "Tên sản phẩm không được rỗng và tối đa 160 ký tự");
        }

        String rawDesc = raw.description() == null ? "" : raw.description().trim();
        if (rawDesc.length() > 1000) {
            return fail(jobId, raw.lineNumber(), rawSku, "DESCRIPTION_TOO_LONG",
                    "Mô tả sản phẩm vượt quá 1000 ký tự");
        }

        BigDecimal parsedPrice;
        try {
            parsedPrice = new BigDecimal(raw.price() == null ? "" : raw.price().trim());
        } catch (NumberFormatException ex) {
            return fail(jobId, raw.lineNumber(), rawSku, "INVALID_PRICE", "Giá sản phẩm không phải số hợp lệ");
        }
        if (parsedPrice.signum() <= 0 || parsedPrice.scale() > 2 || parsedPrice.compareTo(MAX_PRICE) > 0) {
            return fail(jobId, raw.lineNumber(), rawSku, "INVALID_PRICE",
                    "Giá sản phẩm phải > 0, tối đa 2 chữ số thập phân và trong giới hạn hệ thống");
        }

        int parsedStock;
        try {
            parsedStock = Integer.parseInt(raw.stockQuantity() == null ? "" : raw.stockQuantity().trim());
        } catch (NumberFormatException ex) {
            return fail(jobId, raw.lineNumber(), rawSku, "INVALID_STOCK", "Số lượng tồn kho phải là số nguyên");
        }
        if (parsedStock < 0) {
            return fail(jobId, raw.lineNumber(), rawSku, "NEGATIVE_STOCK", "Tồn kho không được âm");
        }

        ProductStatus parsedStatus = ProductStatus.ACTIVE;
        String statusText = raw.status() == null ? "" : raw.status().trim();
        if (!statusText.isEmpty()) {
            try {
                parsedStatus = ProductStatus.valueOf(statusText.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return fail(jobId, raw.lineNumber(), rawSku, "INVALID_STATUS",
                        "Trạng thái phải là ACTIVE hoặc INACTIVE");
            }
        }

        return new ValidationOutcome(
                new ValidatedProductRow(raw.lineNumber(), raw.sku(), raw.name(), raw.description(),
                        parsedPrice, parsedStock, parsedStatus),
                null
        );
    }

    private static ValidationOutcome fail(String jobId, int line, String sku, String code, String msg) {
        String safeSku = sku != null && sku.length() > 120 ? sku.substring(0, 120) : sku;
        return new ValidationOutcome(
                null,
                new ImportRowError(null, jobId, line, safeSku, code, msg, Instant.now())
        );
    }

    public record ValidatedProductRow(
            int lineNumber,
            String rawSku,
            String rawName,
            String rawDescription,
            BigDecimal price,
            int stockQuantity,
            ProductStatus status
    ) {}

    public record ValidationOutcome(
            ValidatedProductRow validRow,
            ImportRowError error
    ) {}
}
