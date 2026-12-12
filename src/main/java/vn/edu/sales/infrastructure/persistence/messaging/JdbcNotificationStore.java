package vn.edu.sales.infrastructure.persistence.messaging;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.NotificationStore;
import vn.edu.sales.domain.model.Notification;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Repository
public class JdbcNotificationStore implements NotificationStore {
    private static final RowMapper<Notification> ROW_MAPPER = JdbcNotificationStore::mapRow;

    private final JdbcTemplate jdbc;

    public JdbcNotificationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Notification createIfAbsent(Notification n) {
        if (n.dedupKey() != null && !n.dedupKey().isBlank()) {
            List<Notification> existing = jdbc.query(
                    "SELECT * FROM notifications WHERE dedup_key = ?",
                    ROW_MAPPER,
                    n.dedupKey()
            );
            if (!existing.isEmpty()) {
                return existing.get(0);
            }
        }
        Instant created = n.createdAt() != null ? n.createdAt() : Instant.now();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO notifications (
                            recipient_user_id, category, title, message,
                            reference_type, reference_id, source_event_id, dedup_key,
                            is_read, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, new String[]{"id"});
                ps.setLong(1, n.recipientUserId());
                ps.setString(2, n.category());
                ps.setString(3, n.title());
                ps.setString(4, n.message());
                ps.setString(5, n.referenceType());
                ps.setString(6, n.referenceId());
                ps.setString(7, n.sourceEventId());
                ps.setString(8, n.dedupKey());
                ps.setBoolean(9, n.read());
                ps.setTimestamp(10, Timestamp.from(created));
                return ps;
            }, keyHolder);
        } catch (DuplicateKeyException dup) {
            if (n.dedupKey() != null) {
                return jdbc.query("SELECT * FROM notifications WHERE dedup_key = ?", ROW_MAPPER, n.dedupKey())
                        .stream().findFirst().orElse(n);
            }
            throw dup;
        }
        Long id = extractGeneratedId(keyHolder);
        return new Notification(
                id,
                n.recipientUserId(),
                n.category(),
                n.title(),
                n.message(),
                n.referenceType(),
                n.referenceId(),
                n.sourceEventId(),
                n.dedupKey(),
                n.read(),
                created,
                null
        );
    }

    @Override
    public List<Notification> findByRecipient(Long userId, int page, int size) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> jdbc.query("""
                SELECT * FROM notifications
                WHERE recipient_user_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ? OFFSET ?
                """,
                ROW_MAPPER,
                userId,
                size,
                page * size
        ));
    }

    @Override
    public long countByRecipient(Long userId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long cnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM notifications WHERE recipient_user_id = ?",
                    Long.class,
                    userId
            );
            return cnt == null ? 0L : cnt;
        });
    }

    @Override
    public long countUnreadByRecipient(Long userId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long cnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM notifications WHERE recipient_user_id = ? AND is_read = FALSE",
                    Long.class,
                    userId
            );
            return cnt == null ? 0L : cnt;
        });
    }

    @Override
    public boolean markRead(Long userId, Long notificationId, Instant readAt) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            int updated = jdbc.update("""
                    UPDATE notifications
                    SET is_read = TRUE,
                        read_at = COALESCE(read_at, ?)
                    WHERE id = ? AND recipient_user_id = ?
                    """, Timestamp.from(readAt), notificationId, userId);
            return updated > 0;
        });
    }

    @Override
    public int markAllRead(Long userId, Instant readAt) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.update("""
                        UPDATE notifications
                        SET is_read = TRUE,
                            read_at = COALESCE(read_at, ?)
                        WHERE recipient_user_id = ? AND is_read = FALSE
                        """, Timestamp.from(readAt), userId)
        );
    }

    @Override
    public List<Long> findActiveAdminUserIds() {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.queryForList(
                        "SELECT id FROM users WHERE role = 'ADMIN' AND status = 'ACTIVE' ORDER BY id ASC",
                        Long.class
                )
        );
    }

    private static Long extractGeneratedId(KeyHolder keyHolder) {
        var keys = keyHolder.getKeys();
        if (keys != null && !keys.isEmpty()) {
            Object raw = keys.get("id");
            if (raw == null) {
                raw = keys.get("ID");
            }
            if (raw == null) {
                raw = keys.get("GENERATED_KEY");
            }
            if (raw instanceof Number n) {
                return n.longValue();
            }
        }
        Number single = keyHolder.getKeyList().size() == 1 && keyHolder.getKeys() != null && keyHolder.getKeys().size() == 1
                ? keyHolder.getKey()
                : null;
        return single != null ? single.longValue() : null;
    }

    private static Notification mapRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp readTs = rs.getTimestamp("read_at");
        return new Notification(
                rs.getLong("id"),
                rs.getLong("recipient_user_id"),
                rs.getString("category"),
                rs.getString("title"),
                rs.getString("message"),
                rs.getString("reference_type"),
                rs.getString("reference_id"),
                rs.getString("source_event_id"),
                rs.getString("dedup_key"),
                rs.getBoolean("is_read"),
                rs.getTimestamp("created_at").toInstant(),
                readTs != null ? readTs.toInstant() : null
        );
    }
}
