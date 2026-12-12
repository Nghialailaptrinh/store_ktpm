package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.ProductImage;
import vn.edu.sales.domain.model.UploadSession;
import vn.edu.sales.domain.model.UploadSessionStatus;
import vn.edu.sales.domain.model.UploadTargetType;
import vn.edu.sales.domain.model.UserAvatar;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface ProductImageStore {

    void createUploadSession(UploadSession session);

    Optional<UploadSession> findUploadSessionForUpdate(String sessionId);

    Optional<UploadSession> findUploadSession(String sessionId);

    void updateUploadSessionStatus(
            String sessionId,
            UploadSessionStatus status,
            Long actualSizeBytes,
            String verifiedObjectKey,
            String failureReason,
            Instant completedAt
    );

    List<UploadSession> findExpiredPendingSessions(Instant now, int limit);

    default boolean tryClaimExpiredPendingSession(String sessionId, String failureReason, Instant now) {
        updateUploadSessionStatus(sessionId, UploadSessionStatus.EXPIRED, null, null, failureReason, now);
        return true;
    }

    List<UploadSession> findRecentSessionsByTarget(UploadTargetType targetType, Long targetId, int limit);

    ProductImage insertProductImage(ProductImage image);

    Optional<ProductImage> findProductImage(Long productId, String imageId);

    List<ProductImage> findProductImages(Long productId);

    List<ProductImage> findProductImagesStrong(Long productId);

    Map<Long, String> findPrimaryObjectKeysByProductIds(List<Long> productIds);

    int nextDisplayOrder(Long productId);

    void clearPrimaryForProduct(Long productId);

    void updateProductImageOrderAndPrimary(Long productId, String imageId, int displayOrder, boolean primary);

    boolean deleteProductImage(Long productId, String imageId);

    Optional<UserAvatar> findUserAvatar(Long userId);

    void upsertUserAvatar(UserAvatar avatar);

    Optional<UserAvatar> deleteUserAvatar(Long userId);
}
