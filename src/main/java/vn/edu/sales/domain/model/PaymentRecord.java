package vn.edu.sales.domain.model;

import java.math.BigDecimal;
import java.time.Instant;

public record PaymentRecord(
        String paymentId,
        Long orderId,
        Long userId,
        BigDecimal amount,
        String currency,
        PaymentStatus status,
        String providerTransactionId,
        String idempotencyKey,
        String failureReason,
        Instant createdAt,
        Instant updatedAt
) {}
