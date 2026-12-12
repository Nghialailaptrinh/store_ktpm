package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.Notification;

import java.time.Instant;
import java.util.List;

public interface NotificationStore {

    Notification createIfAbsent(Notification notification);

    List<Notification> findByRecipient(Long userId, int page, int size);

    long countByRecipient(Long userId);

    long countUnreadByRecipient(Long userId);

    boolean markRead(Long userId, Long notificationId, Instant readAt);

    int markAllRead(Long userId, Instant readAt);

    List<Long> findActiveAdminUserIds();
}
