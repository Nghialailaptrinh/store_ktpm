package vn.edu.sales.domain.model;

import java.time.Instant;

public record UploadSession(
        String id,
        Long ownerUserId,
        UploadTargetType targetType,
        Long targetId,
        String stagingObjectKey,
        String verifiedObjectKey,
        String originalFilename,
        String contentType,
        long declaredSizeBytes,
        Long actualSizeBytes,
        UploadSessionStatus status,
        String failureReason,
        Instant expiresAt,
        Instant createdAt,
        Instant completedAt
) {
    public UploadSession {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Upload session ID không hợp lệ");
        if (ownerUserId == null) throw new IllegalArgumentException("Chủ sở hữu upload không được để trống");
        if (targetType == null) throw new IllegalArgumentException("Loại đối tượng upload không hợp lệ");
        if (targetId == null) throw new IllegalArgumentException("ID đối tượng đích không hợp lệ");
        if (stagingObjectKey == null || stagingObjectKey.isBlank()) throw new IllegalArgumentException("Staging object key không hợp lệ");
        if (contentType == null || contentType.isBlank()) throw new IllegalArgumentException("Content-Type không được để trống");
        if (declaredSizeBytes <= 0) throw new IllegalArgumentException("Kích thước tệp phải lớn hơn 0");
        if (status == null) status = UploadSessionStatus.PENDING;
        if (expiresAt == null) throw new IllegalArgumentException("Thời điểm hết hạn không được để trống");
    }

    public boolean isExpiredAt(Instant now) {
        return now.isAfter(expiresAt);
    }
}
