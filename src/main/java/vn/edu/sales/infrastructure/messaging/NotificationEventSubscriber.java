package vn.edu.sales.infrastructure.messaging;

import vn.edu.sales.application.service.NotificationService;
import vn.edu.sales.domain.model.DomainEventEnvelope;

import java.util.Map;

public class NotificationEventSubscriber implements TransactionalEventSubscriber {
    private final NotificationService notifications;

    public NotificationEventSubscriber(NotificationService notifications) {
        this.notifications = notifications;
    }

    @Override
    public void processInTransaction(DomainEventEnvelope env) {
        Map<String, Object> p = env.payload();
        switch (env.eventType()) {
            case "OrderCreated" -> {
                Long userId = asLong(p.get("userId"));
                String orderCode = asString(p.get("orderCode"), env.aggregateId());
                String total = asString(p.get("totalAmount"), "0");
                if (userId != null) {
                    notifications.notifyUser(
                            userId,
                            "ORDER_CREATED",
                            "Đặt hàng thành công (" + orderCode + ")",
                            "Đơn hàng " + orderCode + " với tổng tiền " + total + " VND đã được ghi nhận.",
                            "ORDER",
                            env.aggregateId(),
                            env.eventId(),
                            "CUSTOMER"
                    );
                }
                notifications.notifyAllAdmins(
                        "ADMIN_NEW_ORDER",
                        "Đơn hàng mới: " + orderCode,
                        "Khách hàng #" + userId + " vừa tạo đơn hàng " + orderCode + " (" + total + " VND).",
                        "ORDER",
                        env.aggregateId(),
                        env.eventId(),
                        "ADMIN"
                );
            }
            case "OrderCancelled" -> {
                Long userId = asLong(p.get("userId"));
                String orderCode = asString(p.get("orderCode"), env.aggregateId());
                if (userId != null) {
                    notifications.notifyUser(
                            userId,
                            "ORDER_CANCELLED",
                            "Đơn hàng đã hủy (" + orderCode + ")",
                            "Đơn hàng " + orderCode + " đã được hủy và hoàn lại tồn kho.",
                            "ORDER",
                            env.aggregateId(),
                            env.eventId(),
                            "CUSTOMER"
                    );
                }
            }
            case "OrderCompleted" -> {
                Long userId = asLong(p.get("userId"));
                String orderCode = asString(p.get("orderCode"), env.aggregateId());
                if (userId != null) {
                    notifications.notifyUser(
                            userId,
                            "ORDER_COMPLETED",
                            "Đơn hàng hoàn tất (" + orderCode + ")",
                            "Đơn hàng " + orderCode + " đã giao thành công. Cảm ơn bạn đã mua sắm!",
                            "ORDER",
                            env.aggregateId(),
                            env.eventId(),
                            "CUSTOMER"
                    );
                }
            }
            case "ShipmentStatusChanged" -> {
                Long userId = asLong(p.get("userId"));
                String orderCode = asString(p.get("orderCode"), env.aggregateId());
                String status = asString(p.get("status"), "UPDATED");
                if (userId != null) {
                    notifications.notifyUser(
                            userId,
                            "SHIPMENT_UPDATED",
                            "Cập nhật vận chuyển (" + orderCode + ")",
                            "Trạng thái đơn/vận đơn " + orderCode + " đã chuyển sang: " + status + ".",
                            "ORDER",
                            env.aggregateId(),
                            env.eventId(),
                            status
                    );
                }
            }
            case "PaymentConfirmed" -> {
                Long userId = asLong(p.get("userId"));
                String orderCode = asString(p.get("orderCode"), env.aggregateId());
                if (userId != null) {
                    notifications.notifyUser(
                            userId,
                            "PAYMENT_CONFIRMED",
                            "Thanh toán thành công (" + orderCode + ")",
                            "Thanh toán cho đơn hàng " + orderCode + " đã được xác nhận.",
                            "ORDER",
                            env.aggregateId(),
                            env.eventId(),
                            "CUSTOMER"
                    );
                }
            }
            case "StockBelowThreshold" -> {
                String sku = asString(p.get("sku"), env.aggregateId());
                String name = asString(p.get("name"), sku);
                String stockAfter = asString(p.get("stockAfter"), "0");
                notifications.notifyAllAdmins(
                        "LOW_STOCK_ALERT",
                        "Cảnh báo tồn kho thấp: " + sku,
                        "Sản phẩm '" + name + "' (" + sku + ") chỉ còn " + stockAfter + " đơn vị tồn kho.",
                        "PRODUCT",
                        env.aggregateId(),
                        env.eventId(),
                        "LOW_STOCK"
                );
            }
            default -> {
                // Ignore unrelated event types
            }
        }
    }

    private static Long asLong(Object val) {
        if (val instanceof Number n) {
            return n.longValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String asString(Object val, String fallback) {
        return val == null ? fallback : String.valueOf(val);
    }
}
