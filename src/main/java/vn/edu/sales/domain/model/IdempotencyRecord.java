package vn.edu.sales.domain.model;

import vn.edu.sales.domain.exception.IdempotencyConflictException;

import java.time.LocalDateTime;
import java.util.Objects;

public record IdempotencyRecord(
        Long userId,
        IdempotencyOperation operation,
        String requestKey,
        String requestHash,
        Long orderId,
        LocalDateTime createdAt
) {
    public IdempotencyRecord {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(requestKey, "requestKey");
        Objects.requireNonNull(requestHash, "requestHash");
        Objects.requireNonNull(orderId, "orderId");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    public void ensureSameRequest(String hash) {
        if (!Objects.equals(this.requestHash, hash)) {
            throw new IdempotencyConflictException(
                    "Idempotency conflict: Khóa request '" + requestKey + "' đã được sử dụng với dữ liệu khác."
            );
        }
    }
}
