package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ProductImageStore;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ForbiddenOperationException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductImage;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.UploadSession;
import vn.edu.sales.domain.model.UploadSessionStatus;
import vn.edu.sales.domain.model.UploadTargetType;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserAvatar;
import vn.edu.sales.domain.model.UserStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class ProductImageService {
    private static final int SIGNATURE_PROBE_BYTES = 32;
    private static final String NO_PRIMARY_SENTINEL = "";

    private final ProductImageStore imageStore;
    private final ObjectStoragePort storage;
    private final ProductRepository products;
    private final UserRepository users;
    private final TransactionRunner transactions;
    private final ProductReadCache productCache;
    private final String stagingBucket;
    private final String verifiedBucket;
    private final Duration uploadUrlTtl;
    private final Duration downloadUrlTtl;
    private final long maxImageBytes;
    private final boolean benchmarkMultipartEnabled;
    private final Clock clock;
    private volatile DomainEventOutboxPort outbox;

    private final ConcurrentHashMap<Long, CachedPrimaryKey> primaryKeyCache = new ConcurrentHashMap<>();
    private final long primaryCacheTtlNanos = Duration.ofSeconds(60).toNanos();

    public ProductImageService(
            ProductImageStore imageStore,
            ObjectStoragePort storage,
            ProductRepository products,
            UserRepository users,
            TransactionRunner transactions,
            ProductReadCache productCache,
            String stagingBucket,
            String verifiedBucket,
            Duration uploadUrlTtl,
            Duration downloadUrlTtl,
            long maxImageBytes,
            boolean benchmarkMultipartEnabled
    ) {
        this(
                imageStore,
                storage,
                products,
                users,
                transactions,
                productCache,
                stagingBucket,
                verifiedBucket,
                uploadUrlTtl,
                downloadUrlTtl,
                maxImageBytes,
                benchmarkMultipartEnabled,
                Clock.systemUTC()
        );
    }

    public ProductImageService(
            ProductImageStore imageStore,
            ObjectStoragePort storage,
            ProductRepository products,
            UserRepository users,
            TransactionRunner transactions,
            ProductReadCache productCache,
            String stagingBucket,
            String verifiedBucket,
            Duration uploadUrlTtl,
            Duration downloadUrlTtl,
            long maxImageBytes,
            boolean benchmarkMultipartEnabled,
            Clock clock
    ) {
        this.imageStore = imageStore;
        this.storage = storage;
        this.products = products;
        this.users = users;
        this.transactions = transactions;
        this.productCache = productCache;
        this.stagingBucket = stagingBucket;
        this.verifiedBucket = verifiedBucket;
        this.uploadUrlTtl = uploadUrlTtl;
        this.downloadUrlTtl = downloadUrlTtl;
        this.maxImageBytes = maxImageBytes;
        this.benchmarkMultipartEnabled = benchmarkMultipartEnabled;
        this.clock = clock;
    }

    public UploadIntentResult createProductUploadIntent(
            String actorEmail,
            Long productId,
            String fileName,
            String contentType,
            long sizeBytes
    ) {
        User admin = requireActiveAdmin(actorEmail);
        requireExistingProduct(productId);
        String normalizedMime = ImageSignatureValidator.normalizeAllowedContentType(contentType);
        validateDeclaredSize(sizeBytes);
        String safeFileName = sanitizeFileName(fileName);
        String ext = ImageSignatureValidator.extensionFor(normalizedMime);

        String imageId = UUID.randomUUID().toString();
        String stagingKey = "products/" + productId + "/pending/" + imageId + "." + ext;
        Instant now = Instant.now(clock);
        Instant expiresAt = now.plus(uploadUrlTtl);

        ObjectStoragePort.PresignedUpload presigned = storage.presignUpload(
                stagingBucket, stagingKey, normalizedMime, uploadUrlTtl
        );

        UploadSession session = new UploadSession(
                imageId,
                admin.id(),
                UploadTargetType.PRODUCT_IMAGE,
                productId,
                stagingKey,
                null,
                safeFileName,
                normalizedMime,
                sizeBytes,
                null,
                UploadSessionStatus.PENDING,
                null,
                expiresAt,
                now,
                null
        );
        transactions.execute(() -> {
            imageStore.createUploadSession(session);
            return null;
        });

        return new UploadIntentResult(
                imageId,
                presigned.uploadUrl(),
                stagingKey,
                presigned.expiresInSeconds(),
                presigned.requiredHeaders(),
                UploadSessionStatus.PENDING.name()
        );
    }

    public ProductImageView completeProductUpload(
            String actorEmail,
            Long productId,
            String imageId,
            Boolean makePrimary,
            Integer requestedDisplayOrder
    ) {
        User admin = requireActiveAdmin(actorEmail);
        requireExistingProduct(productId);

        UploadSession session = imageStore.findUploadSession(imageId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phiên tải ảnh: " + imageId));
        if (session.targetType() != UploadTargetType.PRODUCT_IMAGE || !productId.equals(session.targetId())) {
            throw new ResourceNotFoundException("Phiên tải ảnh không thuộc sản phẩm: " + productId);
        }
        if (!admin.id().equals(session.ownerUserId())) {
            throw new ForbiddenOperationException("Không được phép xác nhận phiên tải ảnh của người dùng khác");
        }
        if (session.status() == UploadSessionStatus.VERIFIED) {
            ProductImage existing = imageStore.findProductImage(productId, imageId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy ảnh đã xác minh: " + imageId));
            return toProductImageView(existing);
        }
        if (session.status() == UploadSessionStatus.EXPIRED) {
            throw new BusinessConflictException("Phiên tải ảnh đã hết hạn");
        }
        if (session.status() == UploadSessionStatus.FAILED) {
            throw new BusinessConflictException("Phiên tải ảnh đã bị từ chối: " + session.failureReason());
        }

        Instant now = Instant.now(clock);
        if (session.isExpiredAt(now)) {
            safeDeleteObject(stagingBucket, session.stagingObjectKey());
            markSessionTerminal(session.id(), UploadSessionStatus.EXPIRED, null, "Phiên tải ảnh quá thời hạn", now);
            throw new BusinessConflictException("Phiên tải ảnh đã hết hạn");
        }

        // Verify uploaded object outside DB transaction so network I/O never holds HikariCP connections
        ObjectStoragePort.StoredObjectMeta meta = storage.headObject(stagingBucket, session.stagingObjectKey())
                .orElseThrow(() -> new BusinessConflictException("Tệp ảnh chưa được tải lên kho lưu trữ"));

        if (meta.sizeBytes() <= 0 || meta.sizeBytes() > maxImageBytes) {
            safeDeleteObject(stagingBucket, session.stagingObjectKey());
            markSessionTerminal(
                    session.id(),
                    UploadSessionStatus.FAILED,
                    meta.sizeBytes(),
                    "Kích thước tệp vượt giới hạn cho phép (" + meta.sizeBytes() + " bytes)",
                    now
            );
            throw new IllegalArgumentException("Kích thước tệp ảnh thực tế vượt giới hạn cho phép (" + maxImageBytes + " bytes)");
        }

        byte[] prefix = storage.readObjectPrefix(stagingBucket, session.stagingObjectKey(), SIGNATURE_PROBE_BYTES);
        try {
            ImageSignatureValidator.verifyHeaderMatchesDeclaredMime(prefix, session.contentType());
        } catch (IllegalArgumentException badSig) {
            safeDeleteObject(stagingBucket, session.stagingObjectKey());
            markSessionTerminal(session.id(), UploadSessionStatus.FAILED, meta.sizeBytes(), badSig.getMessage(), now);
            throw badSig;
        }

        transactions.execute(() -> {
            imageStore.updateUploadSessionStatus(
                    session.id(), UploadSessionStatus.UPLOADED, meta.sizeBytes(), null, null, null
            );
            return null;
        });

        String ext = ImageSignatureValidator.extensionFor(session.contentType());
        String verifiedKey = "products/" + productId + "/" + session.id() + "." + ext;
        storage.copyObject(stagingBucket, session.stagingObjectKey(), verifiedBucket, verifiedKey);
        safeDeleteObject(stagingBucket, session.stagingObjectKey());

        try {
            ProductImage saved = transactions.execute(() -> {
                products.findAllByIdsForUpdate(List.of(productId)).stream().findFirst()
                        .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sản phẩm: " + productId));
                UploadSession lockedSession = imageStore.findUploadSessionForUpdate(imageId)
                        .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phiên tải ảnh: " + imageId));
                if (lockedSession.status() == UploadSessionStatus.VERIFIED) {
                    return imageStore.findProductImage(productId, imageId)
                            .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy ảnh: " + imageId));
                }

                List<ProductImage> currentImages = imageStore.findProductImagesStrong(productId);
                boolean shouldBePrimary = currentImages.isEmpty() || Boolean.TRUE.equals(makePrimary);
                if (shouldBePrimary) {
                    imageStore.clearPrimaryForProduct(productId);
                }
                int displayOrder = requestedDisplayOrder != null
                        ? Math.max(0, requestedDisplayOrder)
                        : imageStore.nextDisplayOrder(productId);

                Instant completedAt = Instant.now(clock);
                imageStore.updateUploadSessionStatus(
                        imageId,
                        UploadSessionStatus.VERIFIED,
                        meta.sizeBytes(),
                        verifiedKey,
                        null,
                        completedAt
                );
                ProductImage created = imageStore.insertProductImage(new ProductImage(
                        imageId,
                        productId,
                        imageId,
                        verifiedKey,
                        session.contentType(),
                        meta.sizeBytes(),
                        displayOrder,
                        shouldBePrimary,
                        admin.id(),
                        completedAt
                ));
                emitProductImageEvent(productId, imageId, "ADDED");
                evictProductCaches(productId);
                return created;
            });
            return toProductImageView(saved);
        } catch (RuntimeException dbFailure) {
            safeDeleteObject(verifiedBucket, verifiedKey);
            throw dbFailure;
        }
    }

    public ProductImageView updateProductImage(
            String actorEmail,
            Long productId,
            String imageId,
            Boolean primary,
            Integer displayOrder
    ) {
        requireActiveAdmin(actorEmail);
        ProductImage updated = transactions.execute(() -> {
            products.findAllByIdsForUpdate(List.of(productId)).stream().findFirst()
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sản phẩm: " + productId));
            ProductImage current = imageStore.findProductImage(productId, imageId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy ảnh sản phẩm: " + imageId));

            boolean nextPrimary = primary != null ? primary : current.primary();
            int nextOrder = displayOrder != null ? displayOrder : current.displayOrder();
            if (nextOrder < 0) {
                throw new IllegalArgumentException("Thứ tự hiển thị không được âm");
            }

            if (Boolean.TRUE.equals(primary)) {
                imageStore.clearPrimaryForProduct(productId);
                nextPrimary = true;
            }
            imageStore.updateProductImageOrderAndPrimary(productId, imageId, nextOrder, nextPrimary);

            // Ensure if product still has verified images, at least one remains primary
            List<ProductImage> after = imageStore.findProductImagesStrong(productId);
            if (!after.isEmpty() && after.stream().noneMatch(ProductImage::primary)) {
                ProductImage promoted = after.stream()
                        .min(Comparator.comparingInt(ProductImage::displayOrder).thenComparing(ProductImage::createdAt))
                        .orElseThrow();
                imageStore.updateProductImageOrderAndPrimary(productId, promoted.imageId(), promoted.displayOrder(), true);
            }

            emitProductImageEvent(productId, imageId, "UPDATED");
            evictProductCaches(productId);
            return imageStore.findProductImage(productId, imageId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy ảnh sản phẩm: " + imageId));
        });
        return toProductImageView(updated);
    }

    public void deleteProductImage(String actorEmail, Long productId, String imageId) {
        requireActiveAdmin(actorEmail);
        ProductImage deleted = transactions.execute(() -> {
            products.findAllByIdsForUpdate(List.of(productId)).stream().findFirst()
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sản phẩm: " + productId));
            ProductImage existing = imageStore.findProductImage(productId, imageId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy ảnh sản phẩm: " + imageId));
            imageStore.deleteProductImage(productId, imageId);

            if (existing.primary()) {
                List<ProductImage> remaining = imageStore.findProductImagesStrong(productId);
                if (!remaining.isEmpty()) {
                    ProductImage nextPrimary = remaining.stream()
                            .min(Comparator.comparingInt(ProductImage::displayOrder).thenComparing(ProductImage::createdAt))
                            .orElseThrow();
                    imageStore.updateProductImageOrderAndPrimary(
                            productId, nextPrimary.imageId(), nextPrimary.displayOrder(), true
                    );
                }
            }
            emitProductImageEvent(productId, imageId, "DELETED");
            evictProductCaches(productId);
            return existing;
        });
        safeDeleteObject(verifiedBucket, deleted.objectKey());
    }

    public List<ProductImageView> listPublicProductImages(Long productId) {
        requireExistingProduct(productId);
        return imageStore.findProductImages(productId).stream()
                .map(this::toProductImageView)
                .toList();
    }

    public AdminProductImagesOverview listAdminProductImages(String actorEmail, Long productId) {
        requireActiveAdmin(actorEmail);
        requireExistingProduct(productId);
        List<ProductImageView> images = imageStore.findProductImagesStrong(productId).stream()
                .map(this::toProductImageView)
                .toList();
        List<UploadSessionView> sessions = imageStore.findRecentSessionsByTarget(
                        UploadTargetType.PRODUCT_IMAGE, productId, 20
                ).stream()
                .map(s -> new UploadSessionView(
                        s.id(),
                        s.originalFilename(),
                        s.contentType(),
                        s.declaredSizeBytes(),
                        s.actualSizeBytes(),
                        s.status().name(),
                        s.failureReason(),
                        s.expiresAt(),
                        s.createdAt(),
                        s.completedAt()
                ))
                .toList();
        return new AdminProductImagesOverview(images, sessions);
    }

    public String resolvePrimaryImageUrl(Long productId) {
        if (productId == null) {
            return null;
        }
        return resolvePrimaryImageUrls(List.of(productId)).get(productId);
    }

    public Map<Long, String> resolvePrimaryImageUrls(List<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        long nowNanos = System.nanoTime();
        Map<Long, String> resolvedUrls = new HashMap<>();
        List<Long> missingIds = new ArrayList<>();

        for (Long id : productIds) {
            if (id == null) {
                continue;
            }
            CachedPrimaryKey cached = primaryKeyCache.get(id);
            if (cached != null && nowNanos < cached.expiresAtNanos()) {
                if (!NO_PRIMARY_SENTINEL.equals(cached.objectKey())) {
                    resolvedUrls.put(id, storage.presignDownload(verifiedBucket, cached.objectKey(), downloadUrlTtl));
                }
            } else {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            Map<Long, String> loadedKeys = imageStore.findPrimaryObjectKeysByProductIds(missingIds);
            long expiresAt = nowNanos + primaryCacheTtlNanos;
            for (Long id : missingIds) {
                String key = loadedKeys.get(id);
                if (key != null && !key.isBlank()) {
                    primaryKeyCache.put(id, new CachedPrimaryKey(key, expiresAt));
                    resolvedUrls.put(id, storage.presignDownload(verifiedBucket, key, downloadUrlTtl));
                } else {
                    primaryKeyCache.put(id, new CachedPrimaryKey(NO_PRIMARY_SENTINEL, expiresAt));
                }
            }
        }
        return resolvedUrls;
    }

    public UploadIntentResult createAvatarUploadIntent(
            String actorEmail,
            String fileName,
            String contentType,
            long sizeBytes
    ) {
        User user = requireActiveUser(actorEmail);
        String normalizedMime = ImageSignatureValidator.normalizeAllowedContentType(contentType);
        validateDeclaredSize(sizeBytes);
        String safeFileName = sanitizeFileName(fileName);
        String ext = ImageSignatureValidator.extensionFor(normalizedMime);

        String uploadId = UUID.randomUUID().toString();
        String stagingKey = "avatars/" + user.id() + "/pending/" + uploadId + "." + ext;
        Instant now = Instant.now(clock);
        Instant expiresAt = now.plus(uploadUrlTtl);

        ObjectStoragePort.PresignedUpload presigned = storage.presignUpload(
                stagingBucket, stagingKey, normalizedMime, uploadUrlTtl
        );

        UploadSession session = new UploadSession(
                uploadId,
                user.id(),
                UploadTargetType.USER_AVATAR,
                user.id(),
                stagingKey,
                null,
                safeFileName,
                normalizedMime,
                sizeBytes,
                null,
                UploadSessionStatus.PENDING,
                null,
                expiresAt,
                now,
                null
        );
        transactions.execute(() -> {
            imageStore.createUploadSession(session);
            return null;
        });

        return new UploadIntentResult(
                uploadId,
                presigned.uploadUrl(),
                stagingKey,
                presigned.expiresInSeconds(),
                presigned.requiredHeaders(),
                UploadSessionStatus.PENDING.name()
        );
    }

    public AvatarView completeAvatarUpload(String actorEmail, String uploadId) {
        User user = requireActiveUser(actorEmail);
        UploadSession session = imageStore.findUploadSession(uploadId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy phiên tải ảnh đại diện: " + uploadId));
        if (session.targetType() != UploadTargetType.USER_AVATAR) {
            throw new ResourceNotFoundException("Phiên tải lên không phải ảnh đại diện: " + uploadId);
        }
        if (!user.id().equals(session.ownerUserId()) || !user.id().equals(session.targetId())) {
            throw new ForbiddenOperationException("Không được phép xác nhận ảnh đại diện của tài khoản khác");
        }
        if (session.status() == UploadSessionStatus.VERIFIED) {
            return getMyAvatar(actorEmail);
        }
        if (session.status() == UploadSessionStatus.EXPIRED || session.status() == UploadSessionStatus.FAILED) {
            throw new BusinessConflictException("Phiên tải ảnh đại diện không còn hiệu lực: " + session.status());
        }

        Instant now = Instant.now(clock);
        if (session.isExpiredAt(now)) {
            safeDeleteObject(stagingBucket, session.stagingObjectKey());
            markSessionTerminal(session.id(), UploadSessionStatus.EXPIRED, null, "Phiên tải ảnh đại diện hết hạn", now);
            throw new BusinessConflictException("Phiên tải ảnh đại diện đã hết hạn");
        }

        ObjectStoragePort.StoredObjectMeta meta = storage.headObject(stagingBucket, session.stagingObjectKey())
                .orElseThrow(() -> new BusinessConflictException("Tệp ảnh đại diện chưa được tải lên kho lưu trữ"));

        if (meta.sizeBytes() <= 0 || meta.sizeBytes() > maxImageBytes) {
            safeDeleteObject(stagingBucket, session.stagingObjectKey());
            markSessionTerminal(session.id(), UploadSessionStatus.FAILED, meta.sizeBytes(), "Kích thước vượt giới hạn", now);
            throw new IllegalArgumentException("Kích thước ảnh đại diện vượt giới hạn cho phép");
        }

        byte[] prefix = storage.readObjectPrefix(stagingBucket, session.stagingObjectKey(), SIGNATURE_PROBE_BYTES);
        try {
            ImageSignatureValidator.verifyHeaderMatchesDeclaredMime(prefix, session.contentType());
        } catch (IllegalArgumentException badSig) {
            safeDeleteObject(stagingBucket, session.stagingObjectKey());
            markSessionTerminal(session.id(), UploadSessionStatus.FAILED, meta.sizeBytes(), badSig.getMessage(), now);
            throw badSig;
        }

        String ext = ImageSignatureValidator.extensionFor(session.contentType());
        String verifiedKey = "avatars/" + user.id() + "/" + session.id() + "." + ext;
        storage.copyObject(stagingBucket, session.stagingObjectKey(), verifiedBucket, verifiedKey);
        safeDeleteObject(stagingBucket, session.stagingObjectKey());

        Optional<UserAvatar> previousAvatar = imageStore.findUserAvatar(user.id());
        Instant completedAt = Instant.now(clock);
        UserAvatar nextAvatar = new UserAvatar(user.id(), verifiedKey, session.contentType(), meta.sizeBytes(), completedAt);

        transactions.execute(() -> {
            imageStore.updateUploadSessionStatus(
                    session.id(), UploadSessionStatus.VERIFIED, meta.sizeBytes(), verifiedKey, null, completedAt
            );
            imageStore.upsertUserAvatar(nextAvatar);
            return null;
        });

        previousAvatar
                .map(UserAvatar::objectKey)
                .filter(oldKey -> !oldKey.equals(verifiedKey))
                .ifPresent(oldKey -> safeDeleteObject(verifiedBucket, oldKey));

        return toAvatarView(nextAvatar);
    }

    public AvatarView getMyAvatar(String actorEmail) {
        User user = requireActiveUser(actorEmail);
        return imageStore.findUserAvatar(user.id())
                .map(this::toAvatarView)
                .orElseGet(() -> new AvatarView(user.id(), null, null, 0L, null));
    }

    public void deleteMyAvatar(String actorEmail) {
        User user = requireActiveUser(actorEmail);
        Optional<UserAvatar> removed = transactions.execute(() -> imageStore.deleteUserAvatar(user.id()));
        removed.ifPresent(a -> safeDeleteObject(verifiedBucket, a.objectKey()));
    }

    /**
     * Deletes orphaned staging objects from `store-staging` for expired PENDING upload sessions
     * and transitions their DB rows to EXPIRED.
     */
    public int cleanupExpiredUploads(int batchLimit) {
        Instant now = Instant.now(clock);
        List<UploadSession> expired = imageStore.findExpiredPendingSessions(now, Math.max(1, batchLimit));
        int cleaned = 0;
        for (UploadSession session : expired) {
            boolean claimed = Boolean.TRUE.equals(transactions.execute(() ->
                    imageStore.tryClaimExpiredPendingSession(
                            session.id(),
                            "Hết hạn không hoàn tất xác nhận",
                            now
                    )
            ));
            if (claimed) {
                safeDeleteObject(stagingBucket, session.stagingObjectKey());
                cleaned++;
            }
        }
        return cleaned;
    }

    /**
     * Isolated Mode A upload path (Backend receives binary payload and transfers to Object Storage).
     * Disabled (`false`) in production; enabled ONLY in isolated BM-P3-01 benchmark runs (Section IV.10).
     */
    public ProductImageView benchmarkDirectTransferUpload(
            String actorEmail,
            Long productId,
            String fileName,
            String contentType,
            byte[] payload
    ) {
        if (!benchmarkMultipartEnabled) {
            throw new ForbiddenOperationException("Đường tải ảnh qua backend chỉ bật trong profile benchmark cô lập");
        }
        User admin = requireActiveAdmin(actorEmail);
        requireExistingProduct(productId);
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("Dữ liệu ảnh trống");
        }
        validateDeclaredSize(payload.length);
        String normalizedMime = ImageSignatureValidator.normalizeAllowedContentType(contentType);
        byte[] prefix = payload.length <= SIGNATURE_PROBE_BYTES
                ? payload
                : java.util.Arrays.copyOf(payload, SIGNATURE_PROBE_BYTES);
        ImageSignatureValidator.verifyHeaderMatchesDeclaredMime(prefix, normalizedMime);

        String imageId = UUID.randomUUID().toString();
        String ext = ImageSignatureValidator.extensionFor(normalizedMime);
        String verifiedKey = "products/" + productId + "/" + imageId + "." + ext;
        storage.putObject(verifiedBucket, verifiedKey, normalizedMime, payload);

        Instant now = Instant.now(clock);
        String safeFileName = sanitizeFileName(fileName);
        ProductImage created = transactions.execute(() -> {
            products.findAllByIdsForUpdate(List.of(productId)).stream().findFirst()
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sản phẩm: " + productId));
            List<ProductImage> currentImages = imageStore.findProductImagesStrong(productId);
            boolean shouldBePrimary = currentImages.isEmpty();
            int displayOrder = imageStore.nextDisplayOrder(productId);
            UploadSession directSession = new UploadSession(
                    imageId,
                    admin.id(),
                    UploadTargetType.PRODUCT_IMAGE,
                    productId,
                    "direct/" + verifiedKey,
                    verifiedKey,
                    safeFileName,
                    normalizedMime,
                    payload.length,
                    (long) payload.length,
                    UploadSessionStatus.VERIFIED,
                    null,
                    now.plus(uploadUrlTtl),
                    now,
                    now
            );
            imageStore.createUploadSession(directSession);
            ProductImage img = imageStore.insertProductImage(new ProductImage(
                    imageId,
                    productId,
                    imageId,
                    verifiedKey,
                    normalizedMime,
                    payload.length,
                    displayOrder,
                    shouldBePrimary,
                    admin.id(),
                    now
            ));
            evictProductCaches(productId);
            return img;
        });
        return toProductImageView(created);
    }

    public void setOutbox(DomainEventOutboxPort outbox) {
        this.outbox = outbox;
    }

    private void emitProductImageEvent(Long productId, String imageId, String action) {
        DomainEventOutboxPort sink = this.outbox;
        if (sink != null && productId != null) {
            sink.enqueue(
                    "ProductImageUpdated",
                    "product.image-updated",
                    "PRODUCT",
                    String.valueOf(productId),
                    System.currentTimeMillis(),
                    Map.of(
                            "productId", productId,
                            "imageId", imageId != null ? imageId : "",
                            "action", action
                    )
            );
        }
    }

    public void evictPrimaryImageCache(Long productId) {
        if (productId != null) {
            primaryKeyCache.remove(productId);
        }
    }

    public void clearPrimaryImageCache() {
        primaryKeyCache.clear();
    }

    private void evictProductCaches(Long productId) {
        primaryKeyCache.remove(productId);
        if (productCache != null) {
            productCache.evict(productId);
        }
    }

    private ProductImageView toProductImageView(ProductImage image) {
        String signedReadUrl = storage.presignDownload(verifiedBucket, image.objectKey(), downloadUrlTtl);
        return new ProductImageView(
                image.imageId(),
                image.productId(),
                image.objectKey(),
                signedReadUrl,
                image.contentType(),
                image.sizeBytes(),
                image.displayOrder(),
                image.primary(),
                image.createdAt()
        );
    }

    private AvatarView toAvatarView(UserAvatar avatar) {
        String signedReadUrl = storage.presignDownload(verifiedBucket, avatar.objectKey(), downloadUrlTtl);
        return new AvatarView(
                avatar.userId(),
                avatar.objectKey(),
                signedReadUrl,
                avatar.sizeBytes(),
                avatar.updatedAt()
        );
    }

    private void markSessionTerminal(
            String sessionId,
            UploadSessionStatus status,
            Long actualSize,
            String reason,
            Instant completedAt
    ) {
        transactions.execute(() -> {
            imageStore.updateUploadSessionStatus(sessionId, status, actualSize, null, reason, completedAt);
            return null;
        });
    }

    private void safeDeleteObject(String bucket, String key) {
        try {
            storage.deleteObjectIfExists(bucket, key);
        } catch (RuntimeException ignored) {
            // Best-effort cleanup; expired session sweep retries if storage was briefly unavailable
        }
    }

    private void validateDeclaredSize(long sizeBytes) {
        if (sizeBytes <= 0) {
            throw new IllegalArgumentException("Kích thước ảnh phải lớn hơn 0");
        }
        if (sizeBytes > maxImageBytes) {
            throw new IllegalArgumentException("Kích thước ảnh vượt giới hạn tối đa " + maxImageBytes + " bytes");
        }
    }

    private String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "image";
        }
        String cleaned = raw.trim().replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        return cleaned.length() > 160 ? cleaned.substring(0, 160) : cleaned;
    }

    private Product requireExistingProduct(Long productId) {
        return products.findById(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sản phẩm: " + productId));
    }

    private User requireActiveAdmin(String email) {
        User user = requireActiveUser(email);
        if (user.role() != Role.ADMIN) {
            throw new ForbiddenOperationException("Chỉ ADMIN được phép quản lý ảnh sản phẩm");
        }
        return user;
    }

    private User requireActiveUser(String email) {
        if (email == null || email.isBlank()) {
            throw new ForbiddenOperationException("Yêu cầu đăng nhập");
        }
        return users.findByEmail(email.toLowerCase(Locale.ROOT))
                .filter(u -> u.status() == UserStatus.ACTIVE)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy tài khoản đang hoạt động"));
    }

    private record CachedPrimaryKey(String objectKey, long expiresAtNanos) {}

    public record UploadIntentResult(
            String imageId,
            String uploadUrl,
            String objectKey,
            int expiresInSeconds,
            Map<String, String> requiredHeaders,
            String status
    ) {}

    public record ProductImageView(
            String imageId,
            Long productId,
            String objectKey,
            String url,
            String contentType,
            long sizeBytes,
            int displayOrder,
            boolean primary,
            Instant createdAt
    ) {}

    public record UploadSessionView(
            String imageId,
            String originalFilename,
            String contentType,
            long declaredSizeBytes,
            Long actualSizeBytes,
            String status,
            String failureReason,
            Instant expiresAt,
            Instant createdAt,
            Instant completedAt
    ) {}

    public record AdminProductImagesOverview(
            List<ProductImageView> images,
            List<UploadSessionView> uploadSessions
    ) {}

    public record AvatarView(
            Long userId,
            String objectKey,
            String url,
            long sizeBytes,
            Instant updatedAt
    ) {}
}
