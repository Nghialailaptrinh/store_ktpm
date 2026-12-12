package vn.edu.sales.domain.model;

import java.math.BigDecimal;
import java.time.Instant;

public record LegacyOrderSnapshot(
        String sourceSystem,
        String orderReference,
        String customerName,
        String customerPhone,
        BigDecimal totalAmountVnd,
        OrderStatus mappedStatus,
        Instant importedAt
) {}
