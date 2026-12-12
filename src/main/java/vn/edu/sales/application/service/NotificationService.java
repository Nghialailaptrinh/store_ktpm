package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.NotificationStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.ForbiddenOperationException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.Notification;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

public class NotificationService {
    private final NotificationStore store;
    private final UserRepository users;
    private final TransactionRunner transactions;
    private final Clock clock;

    public NotificationService(
            NotificationStore store,
            UserRepository users,
            TransactionRunner transactions
    ) {
        this(store, users, transactions, Clock.systemUTC());
    }

    public NotificationService(
            NotificationStore store,
            UserRepository users,
            TransactionRunner transactions,
            Clock clock
    ) {
        this.store = store;
        this.users = users;
        this.transactions = transactions;
        this.clock = clock;
    }

    public NotificationPage listMine(String actorEmail, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("page phải >= 0 và size trong khoảng 1-100");
        }
        User actor = requireActiveUser(actorEmail);
        List<Notification> items = store.findByRecipient(actor.id(), page, size);
        long total = store.countByRecipient(actor.id());
        long unread = store.countUnreadByRecipient(actor.id());
        int totalPages = total == 0 ? 0 : (int) ((total + size - 1) / size);
        return new NotificationPage(items, page, size, total, totalPages, unread);
    }

    public long getUnreadCount(String actorEmail) {
        User actor = requireActiveUser(actorEmail);
        return store.countUnreadByRecipient(actor.id());
    }

    public void markRead(String actorEmail, Long notificationId) {
        User actor = requireActiveUser(actorEmail);
        Instant now = Instant.now(clock);
        boolean updated = transactions.execute(() -> store.markRead(actor.id(), notificationId, now));
        if (!updated) {
            throw new ResourceNotFoundException("Không tìm thấy thông báo: " + notificationId);
        }
    }

    public int markAllRead(String actorEmail) {
        User actor = requireActiveUser(actorEmail);
        Instant now = Instant.now(clock);
        return transactions.execute(() -> store.markAllRead(actor.id(), now));
    }

    public Notification notifyUser(
            Long recipientUserId,
            String category,
            String title,
            String message,
            String referenceType,
            String referenceId,
            String sourceEventId,
            String dedupSuffix
    ) {
        Instant now = Instant.now(clock);
        String dedupKey = sourceEventId != null
                ? sourceEventId + ":U:" + recipientUserId + (dedupSuffix != null ? ":" + dedupSuffix : "")
                : null;
        return store.createIfAbsent(new Notification(
                null,
                recipientUserId,
                category,
                title,
                message,
                referenceType,
                referenceId,
                sourceEventId,
                dedupKey,
                false,
                now,
                null
        ));
    }

    public int notifyAllAdmins(
            String category,
            String title,
            String message,
            String referenceType,
            String referenceId,
            String sourceEventId,
            String dedupSuffix
    ) {
        List<Long> adminIds = store.findActiveAdminUserIds();
        Instant now = Instant.now(clock);
        int count = 0;
        for (Long adminId : adminIds) {
            String dedupKey = sourceEventId != null
                    ? sourceEventId + ":A:" + adminId + (dedupSuffix != null ? ":" + dedupSuffix : "")
                    : null;
            store.createIfAbsent(new Notification(
                    null,
                    adminId,
                    category,
                    title,
                    message,
                    referenceType,
                    referenceId,
                    sourceEventId,
                    dedupKey,
                    false,
                    now,
                    null
            ));
            count++;
        }
        return count;
    }

    private User requireActiveUser(String email) {
        if (email == null || email.isBlank()) {
            throw new ForbiddenOperationException("Yêu cầu đăng nhập");
        }
        return users.findByEmail(email.toLowerCase(Locale.ROOT))
                .filter(u -> u.status() == UserStatus.ACTIVE)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy tài khoản đang hoạt động"));
    }

    public record NotificationPage(
            List<Notification> items,
            int page,
            int size,
            long totalElements,
            int totalPages,
            long unreadCount
    ) {}
}
