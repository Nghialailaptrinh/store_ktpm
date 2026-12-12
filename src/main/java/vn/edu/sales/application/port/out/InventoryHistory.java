package vn.edu.sales.application.port.out;

import java.util.List;

public interface InventoryHistory {
    record Page(List<InventoryStore.Movement> items, int page, int size, long totalElements, long totalPages) {}

    Page page(Long productId, int page, int size, String type);

    InventoryStore.Movement byReference(Long productId, String reference);
}
