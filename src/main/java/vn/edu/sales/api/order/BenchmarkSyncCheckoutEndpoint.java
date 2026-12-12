package vn.edu.sales.api.order;

import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.api.order.OrderController.CreateOrderRequest;
import vn.edu.sales.api.order.OrderController.OrderResponse;
import vn.edu.sales.application.service.NotificationService;
import vn.edu.sales.application.service.OrderCommandService;
import vn.edu.sales.application.service.OrderService;
import vn.edu.sales.domain.model.Order;

/**
 * Isolated Mode A synchronous checkout + inline notification dispatch baseline endpoint.
 * Registered ONLY when `app.messaging.benchmark-sync-enabled=true` for BM-P3-02 (P3-PUBSUB) A/B comparison.
 */
@RestController
@ConditionalOnProperty(name = "app.messaging.benchmark-sync-enabled", havingValue = "true")
public class BenchmarkSyncCheckoutEndpoint {
    private final OrderCommandService orderCommands;
    private final NotificationService notifications;
    private final long syncDispatchDelayMs;

    public BenchmarkSyncCheckoutEndpoint(
            OrderCommandService orderCommands,
            NotificationService notifications,
            @Value("${app.messaging.benchmark-sync-dispatch-delay-ms:25}") long syncDispatchDelayMs
    ) {
        this.orderCommands = orderCommands;
        this.notifications = notifications;
        this.syncDispatchDelayMs = Math.max(0L, syncDispatchDelayMs);
    }

    @PostMapping("/api/orders/benchmark-sync")
    @ResponseStatus(HttpStatus.CREATED)
    public OrderResponse createOrderWithSynchronousSideEffects(
            Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request
    ) {
        Order created = orderCommands.createDirect(
                new OrderCommandService.DirectOrderRequest(
                        authentication.getName(),
                        request.recipientName(),
                        request.recipientPhone(),
                        request.shippingAddress(),
                        request.items().stream()
                                .map(line -> new OrderService.CreateLine(line.productId(), line.quantity()))
                                .toList()
                ),
                idempotencyKey
        );

        String dedup = "SYNC-" + created.id();
        notifications.notifyUser(
                created.userId(),
                "ORDER_CREATED",
                "Đặt hàng thành công (" + created.orderCode() + ")",
                "Đơn hàng " + created.orderCode() + " đã được ghi nhận đồng bộ.",
                "ORDER",
                String.valueOf(created.id()),
                dedup,
                "CUSTOMER"
        );
        notifications.notifyAllAdmins(
                "ADMIN_NEW_ORDER",
                "Đơn hàng mới: " + created.orderCode(),
                "Đơn hàng mới " + created.orderCode() + " vừa được tạo đồng bộ.",
                "ORDER",
                String.valueOf(created.id()),
                dedup,
                "ADMIN"
        );

        if (syncDispatchDelayMs > 0) {
            try {
                Thread.sleep(syncDispatchDelayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        return OrderResponse.from(created);
    }
}
