package vn.edu.sales.domain.model;

import java.time.Instant;

public record ProductImage(
        String imageId,
        Long productId,
        String uploadSessionId,
        String objectKey,
        String contentType,
        long sizeBytes,
        int displayOrder,
        boolean primary,
        Long uploadedByUserId,
        Instant createdAt
) {
    public ProductImage {
        if (imageId == null || imageId.isBlank()) throw new IllegalArgumentException("Image ID không được để trống");
        if (productId == null) throw new IllegalArgumentException("Product ID không được để trống");
        if (objectKey == null || objectKey.isBlank()) throw new IllegalArgumentException("Object key không được để trống");
        if (contentType == null || contentType.isBlank()) throw new IllegalArgumentException("Content-Type không được để trống");
        if (sizeBytes <= 0) throw new IllegalArgumentException("Kích thước ảnh phải lớn hơn 0");
        if (displayOrder < 0) throw new IllegalArgumentException("Thứ tự hiển thị không được âm");
        if (uploadedByUserId == null) throw new IllegalArgumentException("Người tải lên không được để trống");
    }
}
