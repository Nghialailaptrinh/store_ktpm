package vn.edu.sales.domain.model;

import java.math.BigDecimal;

public record ShippingQuote(
        String quoteId,
        BigDecimal feeVnd,
        String currency,
        int estimatedDays
) {
    public ShippingQuote {
        if (feeVnd == null || feeVnd.signum() < 0) {
            throw new IllegalArgumentException("Phí vận chuyển không hợp lệ");
        }
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("Đơn vị tiền tệ vận chuyển không hợp lệ");
        }
        if (estimatedDays < 0) {
            throw new IllegalArgumentException("Số ngày giao dự kiến không hợp lệ");
        }
    }
}
