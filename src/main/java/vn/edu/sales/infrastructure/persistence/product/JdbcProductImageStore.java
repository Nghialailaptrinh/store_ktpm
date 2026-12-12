package vn.edu.sales.infrastructure.persistence.product;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.ProductImageStore;
import vn.edu.sales.domain.model.ProductImage;
import vn.edu.sales.domain.model.UploadSession;
import vn.edu.sales.domain.model.UploadSessionStatus;
import vn.edu.sales.domain.model.UploadTargetType;
import vn.edu.sales.domain.model.UserAvatar;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;
import vn.edu.sales.infrastructure.persistence.ReplicaHealthMonitor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

@Repository
public class JdbcProductImageStore implements ProductImageStore {
    private static final RowMapper<UploadSession> SESSION_MAPPER = JdbcProductImageStore::mapSession;
    private static final RowMapper<ProductImage> IMAGE_MAPPER = JdbcProductImageStore::mapImage;
    private static final RowMapper<UserAvatar> AVATAR_MAPPER = JdbcProductImageStore::mapAvatar;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final ReplicaHealthMonitor replicaMonitor;

    @Autowired
    public JdbcProductImageStore(
            JdbcTemplate jdbc,
            @Autowired(required = false) ReplicaHealthMonitor replicaMonitor
    ) {
        this.jdbc = jdbc;
        this.namedJdbc = new NamedParameterJdbcTemplate(jdbc);
        this.replicaMonitor = replicaMonitor;
    }

    @Override
    public void createUploadSession(UploadSession s) {
        jdbc.update("""
                INSERT INTO upload_sessions (
                    id, owner_user_id, target_type, target_id, staging_object_key, verified_object_key,
                    original_filename, content_type, declared_size_bytes, actual_size_bytes,
                    status, failure_reason, expires_at, created_at, completed_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                s.id(),
                s.ownerUserId(),
                s.targetType().name(),
                s.targetId(),
                s.stagingObjectKey(),
                s.verifiedObjectKey(),
                s.originalFilename(),
                s.contentType(),
                s.declaredSizeBytes(),
                s.actualSizeBytes(),
                s.status().name(),
                s.failureReason(),
                Timestamp.from(s.expiresAt()),
                Timestamp.from(s.createdAt() != null ? s.createdAt() : Instant.now()),
                s.completedAt() != null ? Timestamp.from(s.completedAt()) : null
        );
    }

    @Override
    public Optional<UploadSession> findUploadSessionForUpdate(String sessionId) {
        List<UploadSession> rows = jdbc.query(
                "SELECT * FROM upload_sessions WHERE id = ? FOR UPDATE",
                SESSION_MAPPER,
                sessionId
        );
        return rows.stream().findFirst();
    }

    @Override
    public Optional<UploadSession> findUploadSession(String sessionId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            List<UploadSession> rows = jdbc.query(
                    "SELECT * FROM upload_sessions WHERE id = ?",
                    SESSION_MAPPER,
                    sessionId
            );
            return rows.stream().findFirst();
        });
    }

    @Override
    public void updateUploadSessionStatus(
            String sessionId,
            UploadSessionStatus status,
            Long actualSizeBytes,
            String verifiedObjectKey,
            String failureReason,
            Instant completedAt
    ) {
        jdbc.update("""
                UPDATE upload_sessions
                SET status = ?,
                    actual_size_bytes = COALESCE(?, actual_size_bytes),
                    verified_object_key = COALESCE(?, verified_object_key),
                    failure_reason = ?,
                    completed_at = COALESCE(?, completed_at)
                WHERE id = ?
                """,
                status.name(),
                actualSizeBytes,
                verifiedObjectKey,
                failureReason,
                completedAt != null ? Timestamp.from(completedAt) : null,
                sessionId
        );
    }

    @Override
    public List<UploadSession> findExpiredPendingSessions(Instant now, int limit) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.query("""
                SELECT * FROM upload_sessions
                WHERE status = 'PENDING' AND expires_at < ?
                ORDER BY expires_at ASC
                LIMIT ?
                """,
                SESSION_MAPPER,
                Timestamp.from(now),
                limit
        ));
    }

    @Override
    public boolean tryClaimExpiredPendingSession(String sessionId, String failureReason, Instant now) {
        int updated = jdbc.update("""
                UPDATE upload_sessions
                SET status = 'EXPIRED',
                    failure_reason = ?,
                    completed_at = COALESCE(?, completed_at)
                WHERE id = ? AND status = 'PENDING' AND expires_at < ?
                """,
                failureReason,
                Timestamp.from(now),
                sessionId,
                Timestamp.from(now)
        );
        return updated == 1;
    }

    @Override
    public List<UploadSession> findRecentSessionsByTarget(UploadTargetType targetType, Long targetId, int limit) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.query("""
                SELECT * FROM upload_sessions
                WHERE target_type = ? AND target_id = ?
                ORDER BY created_at DESC
                LIMIT ?
                """,
                SESSION_MAPPER,
                targetType.name(),
                targetId,
                limit
        ));
    }

    @Override
    public ProductImage insertProductImage(ProductImage image) {
        Instant created = image.createdAt() != null ? image.createdAt() : Instant.now();
        jdbc.update("""
                INSERT INTO product_images (
                    image_id, product_id, upload_session_id, object_key, content_type,
                    size_bytes, display_order, is_primary, uploaded_by_user_id, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                image.imageId(),
                image.productId(),
                image.uploadSessionId(),
                image.objectKey(),
                image.contentType(),
                image.sizeBytes(),
                image.displayOrder(),
                image.primary(),
                image.uploadedByUserId(),
                Timestamp.from(created)
        );
        return new ProductImage(
                image.imageId(),
                image.productId(),
                image.uploadSessionId(),
                image.objectKey(),
                image.contentType(),
                image.sizeBytes(),
                image.displayOrder(),
                image.primary(),
                image.uploadedByUserId(),
                created
        );
    }

    @Override
    public Optional<ProductImage> findProductImage(Long productId, String imageId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            List<ProductImage> rows = jdbc.query(
                    "SELECT * FROM product_images WHERE product_id = ? AND image_id = ?",
                    IMAGE_MAPPER,
                    productId,
                    imageId
            );
            return rows.stream().findFirst();
        });
    }

    @Override
    public List<ProductImage> findProductImages(Long productId) {
        return runEventualRead(() -> queryProductImages(productId));
    }

    @Override
    public List<ProductImage> findProductImagesStrong(Long productId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> queryProductImages(productId));
    }

    private List<ProductImage> queryProductImages(Long productId) {
        return jdbc.query("""
                SELECT * FROM product_images
                WHERE product_id = ?
                ORDER BY is_primary DESC, display_order ASC, created_at ASC
                """,
                IMAGE_MAPPER,
                productId
        );
    }

    @Override
    public Map<Long, String> findPrimaryObjectKeysByProductIds(List<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        return runEventualRead(() -> {
            MapSqlParameterSource params = new MapSqlParameterSource("ids", productIds);
            Map<Long, String> result = new HashMap<>();
            namedJdbc.query("""
                    SELECT product_id, object_key
                    FROM product_images
                    WHERE product_id IN (:ids) AND is_primary = TRUE
                    ORDER BY created_at DESC
                    """,
                    params,
                    rs -> {
                        result.putIfAbsent(rs.getLong("product_id"), rs.getString("object_key"));
                    }
            );
            return result;
        });
    }

    @Override
    public int nextDisplayOrder(Long productId) {
        Integer maxOrder = jdbc.queryForObject(
                "SELECT COALESCE(MAX(display_order), -1) FROM product_images WHERE product_id = ?",
                Integer.class,
                productId
        );
        return (maxOrder == null ? -1 : maxOrder) + 1;
    }

    @Override
    public void clearPrimaryForProduct(Long productId) {
        jdbc.update("UPDATE product_images SET is_primary = FALSE WHERE product_id = ? AND is_primary = TRUE", productId);
    }

    @Override
    public void updateProductImageOrderAndPrimary(Long productId, String imageId, int displayOrder, boolean primary) {
        jdbc.update(
                "UPDATE product_images SET display_order = ?, is_primary = ? WHERE product_id = ? AND image_id = ?",
                displayOrder,
                primary,
                productId,
                imageId
        );
    }

    @Override
    public boolean deleteProductImage(Long productId, String imageId) {
        return jdbc.update("DELETE FROM product_images WHERE product_id = ? AND image_id = ?", productId, imageId) > 0;
    }

    @Override
    public Optional<UserAvatar> findUserAvatar(Long userId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            List<UserAvatar> rows = jdbc.query("SELECT * FROM user_avatars WHERE user_id = ?", AVATAR_MAPPER, userId);
            return rows.stream().findFirst();
        });
    }

    @Override
    public void upsertUserAvatar(UserAvatar avatar) {
        int updated = jdbc.update("""
                UPDATE user_avatars
                SET object_key = ?, content_type = ?, size_bytes = ?, updated_at = ?
                WHERE user_id = ?
                """,
                avatar.objectKey(),
                avatar.contentType(),
                avatar.sizeBytes(),
                Timestamp.from(avatar.updatedAt()),
                avatar.userId()
        );
        if (updated == 0) {
            jdbc.update("""
                    INSERT INTO user_avatars (user_id, object_key, content_type, size_bytes, updated_at)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    avatar.userId(),
                    avatar.objectKey(),
                    avatar.contentType(),
                    avatar.sizeBytes(),
                    Timestamp.from(avatar.updatedAt())
            );
        }
    }

    @Override
    public Optional<UserAvatar> deleteUserAvatar(Long userId) {
        Optional<UserAvatar> existing = findUserAvatar(userId);
        if (existing.isPresent()) {
            jdbc.update("DELETE FROM user_avatars WHERE user_id = ?", userId);
        }
        return existing;
    }

    private <T> T runEventualRead(Supplier<T> readOp) {
        if (replicaMonitor != null) {
            return replicaMonitor.executeEventualRead(readOp);
        }
        return readOp.get();
    }

    private static UploadSession mapSession(ResultSet rs, int rowNum) throws SQLException {
        long actual = rs.getLong("actual_size_bytes");
        Long actualBoxed = rs.wasNull() ? null : actual;
        Timestamp completedTs = rs.getTimestamp("completed_at");
        return new UploadSession(
                rs.getString("id"),
                rs.getLong("owner_user_id"),
                UploadTargetType.valueOf(rs.getString("target_type")),
                rs.getLong("target_id"),
                rs.getString("staging_object_key"),
                rs.getString("verified_object_key"),
                rs.getString("original_filename"),
                rs.getString("content_type"),
                rs.getLong("declared_size_bytes"),
                actualBoxed,
                UploadSessionStatus.valueOf(rs.getString("status")),
                rs.getString("failure_reason"),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getTimestamp("created_at").toInstant(),
                completedTs != null ? completedTs.toInstant() : null
        );
    }

    private static ProductImage mapImage(ResultSet rs, int rowNum) throws SQLException {
        return new ProductImage(
                rs.getString("image_id"),
                rs.getLong("product_id"),
                rs.getString("upload_session_id"),
                rs.getString("object_key"),
                rs.getString("content_type"),
                rs.getLong("size_bytes"),
                rs.getInt("display_order"),
                rs.getBoolean("is_primary"),
                rs.getLong("uploaded_by_user_id"),
                rs.getTimestamp("created_at").toInstant()
        );
    }

    private static UserAvatar mapAvatar(ResultSet rs, int rowNum) throws SQLException {
        return new UserAvatar(
                rs.getLong("user_id"),
                rs.getString("object_key"),
                rs.getString("content_type"),
                rs.getLong("size_bytes"),
                rs.getTimestamp("updated_at").toInstant()
        );
    }
}
