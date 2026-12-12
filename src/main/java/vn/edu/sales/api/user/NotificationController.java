package vn.edu.sales.api.user;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.service.NotificationService;
import vn.edu.sales.domain.model.Notification;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/users/me/notifications")
public class NotificationController {
    private final NotificationService notifications;

    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    @GetMapping
    public PagedNotifications listMine(
            Authentication authentication,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "15") int size
    ) {
        NotificationService.NotificationPage result = notifications.listMine(authentication.getName(), page, size);
        return new PagedNotifications(
                result.items().stream().map(NotificationResponse::from).toList(),
                result.page(),
                result.size(),
                result.totalElements(),
                result.totalPages(),
                result.unreadCount()
        );
    }

    @GetMapping("/unread-count")
    public UnreadCountResponse unreadCount(Authentication authentication) {
        return new UnreadCountResponse(notifications.getUnreadCount(authentication.getName()));
    }

    @PatchMapping("/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markRead(Authentication authentication, @PathVariable Long id) {
        notifications.markRead(authentication.getName(), id);
    }

    @PostMapping("/read-all")
    public MarkAllReadResponse markAllRead(Authentication authentication) {
        return new MarkAllReadResponse(notifications.markAllRead(authentication.getName()));
    }

    public record NotificationResponse(
            Long id,
            String category,
            String title,
            String message,
            String referenceType,
            String referenceId,
            boolean read,
            Instant createdAt,
            Instant readAt
    ) {
        public static NotificationResponse from(Notification n) {
            return new NotificationResponse(
                    n.id(),
                    n.category(),
                    n.title(),
                    n.message(),
                    n.referenceType(),
                    n.referenceId(),
                    n.read(),
                    n.createdAt(),
                    n.readAt()
            );
        }
    }

    public record PagedNotifications(
            List<NotificationResponse> items,
            int page,
            int size,
            long totalElements,
            int totalPages,
            long unreadCount
    ) {}

    public record UnreadCountResponse(long unreadCount) {}

    public record MarkAllReadResponse(int markedCount) {}
}
