package vn.edu.sales.domain.model;

import java.time.Instant;

public record Notification(
        Long id,
        Long recipientUserId,
        String category,
        String title,
        String message,
        String referenceType,
        String referenceId,
        String sourceEventId,
        String dedupKey,
        boolean read,
        Instant createdAt,
        Instant readAt
) {
    public Notification {
        if (recipientUserId == null) throw new IllegalArgumentException("recipientUserId không được để trống");
        if (category == null || category.isBlank()) throw new IllegalArgumentException("category không được để trống");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("title không được để trống");
        if (message == null || message.isBlank()) throw new IllegalArgumentException("message không được để trống");
    }
}
