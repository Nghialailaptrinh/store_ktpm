package vn.edu.sales.domain.model;

import java.time.Instant;

public record UserAvatar(
        Long userId,
        String objectKey,
        String contentType,
        long sizeBytes,
        Instant updatedAt
) {
    public UserAvatar {
        if (userId == null) throw new IllegalArgumentException("User ID không được để trống");
        if (objectKey == null || objectKey.isBlank()) throw new IllegalArgumentException("Avatar object key không được để trống");
        if (contentType == null || contentType.isBlank()) throw new IllegalArgumentException("Content-Type không được để trống");
        if (sizeBytes <= 0) throw new IllegalArgumentException("Kích thước ảnh đại diện phải lớn hơn 0");
    }
}
