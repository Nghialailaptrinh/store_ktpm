package vn.edu.sales.domain.model;

import java.time.Instant;

public record ImportRowError(
        Long id,
        String jobId,
        int lineNumber,
        String rawSku,
        String errorCode,
        String errorMessage,
        Instant createdAt
) {}
