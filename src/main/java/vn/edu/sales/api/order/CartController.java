package vn.edu.sales.api.order;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import vn.edu.sales.application.port.out.CartStore;
import vn.edu.sales.application.service.CartService;
import vn.edu.sales.application.service.OrderCommandService;

import java.math.BigDecimal;
import java.util.List;

@RestController
@RequestMapping("/api/cart")
public class CartController {
    private final CartService service;
    private final OrderCommandService orderCommandService;

    public CartController(CartService service, OrderCommandService orderCommandService) {
        this.service = service;
        this.orderCommandService = orderCommandService;
    }
    @GetMapping
    public List<Line> mine(Authentication authentication) {
        return service.mine(authentication.getName()).stream().map(Line::from).toList();
    }

    @PutMapping("/items/{productId}")
    public List<Line> put(Authentication authentication, @PathVariable Long productId,
                                    @Valid @RequestBody QuantityRequest request) {
        return service.put(authentication.getName(), productId, request.quantity()).stream().map(Line::from).toList();
    }

    @PostMapping("/items/{productId}/increment")
    public List<Line> increment(Authentication authentication, @PathVariable Long productId,
                                          @Valid @RequestBody QuantityRequest request) {
        return service.increment(authentication.getName(), productId, request.quantity()).stream().map(Line::from).toList();
    }

    @DeleteMapping("/items/{productId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(Authentication authentication, @PathVariable Long productId) {
        service.remove(authentication.getName(), productId);
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void clear(Authentication authentication) { service.clear(authentication.getName()); }

    @PostMapping("/checkout")
    @ResponseStatus(HttpStatus.CREATED)
    public OrderController.OrderResponse checkout(
            Authentication authentication,
            @Valid @RequestBody CheckoutRequest request,
            @Parameter(description = "Tùy chọn; tối đa 120 ký tự. Gửi lại cùng key và cùng nội dung để nhận lại đơn đã tạo.",
                    schema = @Schema(maxLength = 120))
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        if (idempotencyKey != null) {
            OrderCommandService.CartCheckoutRequest checkoutRequest = new OrderCommandService.CartCheckoutRequest(
                    authentication.getName(), request.recipientName(),
                    request.recipientPhone(), request.shippingAddress()
            );
            return OrderController.OrderResponse.from(orderCommandService.checkoutCart(checkoutRequest, idempotencyKey));
        }
        return OrderController.OrderResponse.from(service.checkout(authentication.getName(),
                request.recipientName(), request.recipientPhone(), request.shippingAddress()));
    }

    public record Line(Long productId, String sku, String name, BigDecimal unitPrice,
                       int stockQuantity, String productStatus, int quantity) {
        static Line from(CartStore.Line line) {
            return new Line(line.productId(), line.sku(), line.name(), line.unitPrice(),
                    line.stockQuantity(), line.productStatus(), line.quantity());
        }
    }

    public record QuantityRequest(@NotNull @Min(1) Integer quantity) {}

    public record CheckoutRequest(@NotBlank @Size(max = 120) String recipientName,
                                  @NotBlank @Size(max = 30) String recipientPhone,
                                  @NotBlank @Size(max = 500) String shippingAddress) {}
}
