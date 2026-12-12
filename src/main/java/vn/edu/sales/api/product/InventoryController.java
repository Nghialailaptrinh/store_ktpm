package vn.edu.sales.api.product;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import vn.edu.sales.application.port.out.InventoryStore;
import vn.edu.sales.application.service.InventoryService;

import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/admin/products/{productId}/inventory")
public class InventoryController {
    private final InventoryService service;
    public InventoryController(InventoryService service) { this.service = service; }

    @GetMapping
    public MovementPage movements(@PathVariable Long productId, @RequestParam(defaultValue = "0") int page,
                                  @RequestParam(defaultValue = "20") int size, @RequestParam(required = false) String type) {
        var result = service.history(productId, page, size, type);
        return new MovementPage(result.items().stream().map(Movement::from).toList(), page, size,
                result.totalElements(), result.totalPages());
    }

    public record MovementPage(List<Movement> items, int page, int size, long totalElements, long totalPages) {}

    @PostMapping("/adjustments")
    @ResponseStatus(HttpStatus.CREATED)
    public Movement adjust(Authentication authentication, @PathVariable Long productId,
                                          @Valid @RequestBody AdjustmentRequest request) {
        return Movement.from(service.adjust(authentication.getName(), productId, request.quantityChange(), request.note()));
    }

    public record Movement(Long id, Long productId, Long orderId, String type, int quantityChange,
                           int stockBefore, int stockAfter, String referenceCode, String note,
                           Long actorUserId, LocalDateTime createdAt) {
        static Movement from(InventoryStore.Movement movement) {
            return new Movement(movement.id(), movement.productId(), movement.orderId(), movement.type(),
                    movement.quantityChange(), movement.stockBefore(), movement.stockAfter(),
                    movement.referenceCode(), movement.note(), movement.actorUserId(), movement.createdAt());
        }
    }

    public record AdjustmentRequest(@NotNull Integer quantityChange, @Size(max = 500) String note) {}
}
