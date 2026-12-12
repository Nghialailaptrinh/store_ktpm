package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.*;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.UserStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public class ProductService {
    private static final int LOW_STOCK_THRESHOLD = 5;

    private final ProductRepository productRepository;
    private final InventoryStore inventory;
    private final TransactionRunner transactions;
    private final UserRepository users;
    private final ProductReadCache cache;
    private final ProductQueryService queryService;
    private final DomainEventOutboxPort outbox;

    public ProductService(ProductRepository productRepository, InventoryStore inventory,
                          TransactionRunner transactions, UserRepository users) {
        this(productRepository, inventory, transactions, users, null, new ProductQueryService(productRepository, null), null);
    }

    public ProductService(ProductRepository productRepository, InventoryStore inventory,
                          TransactionRunner transactions, UserRepository users,
                          ProductReadCache cache) {
        this(productRepository, inventory, transactions, users, cache, new ProductQueryService(productRepository, cache), null);
    }

    public ProductService(ProductRepository productRepository, InventoryStore inventory,
                          TransactionRunner transactions, UserRepository users,
                          ProductReadCache cache, ProductQueryService queryService) {
        this(productRepository, inventory, transactions, users, cache, queryService, null);
    }

    public ProductService(ProductRepository productRepository, InventoryStore inventory,
                          TransactionRunner transactions, UserRepository users,
                          ProductReadCache cache, ProductQueryService queryService,
                          DomainEventOutboxPort outbox) {
        this.productRepository = productRepository;
        this.inventory = inventory;
        this.transactions = transactions;
        this.users = users;
        this.cache = cache;
        this.queryService = queryService;
        this.outbox = outbox;
    }

    public List<Product> getAllActive() {
        return productRepository.findAllActive();
    }

    public ProductPage search(String query, int page, int size) {
        return queryService.search(query, page, size);
    }

    public Product getById(Long id) {
        return queryService.getById(id);
    }

    public Product create(String actorEmail, String sku, String name, String description, BigDecimal price, int stockQuantity) {
        return transactions.execute(() -> {
            Long actorId = activeAdminId(actorEmail);
            String normalizedSku = normalizeSku(sku);
            if (productRepository.existsBySku(normalizedSku)) {
                throw new BusinessConflictException("SKU đã tồn tại: " + normalizedSku);
            }
            Product product = new Product(null, normalizedSku, name.trim(), normalizeDescription(description),
                    price, stockQuantity, ProductStatus.ACTIVE, null);
            Product saved = productRepository.save(product);
            if (stockQuantity > 0) inventory.record(saved.id(), null, "OPENING_BALANCE", stockQuantity,
                    0, stockQuantity, newReference("OPEN"), "Tồn kho ban đầu", actorId);
            emitProductEvent("ProductCreated", "product.created", saved, null);
            if (cache != null) {
                cache.evict(saved.id());
            }
            return saved;
        });
    }

    public Product update(String actorEmail, Long id, String name, String description, BigDecimal price, int stockQuantity) {
        return transactions.execute(() -> {
            Long actorId = activeAdminId(actorEmail);
            Product existing = locked(id);
            Product saved = productRepository.save(new Product(existing.id(), existing.sku(), name.trim(),
                    normalizeDescription(description), price, stockQuantity, existing.status(), existing.version()));
            recordAdjustment(existing, stockQuantity, actorId);
            emitProductEvent("ProductUpdated", "product.updated", saved, existing);
            if (cache != null) {
                cache.evict(id);
            }
            return saved;
        });
    }

    public Product updateStock(String actorEmail, Long id, int stockQuantity) {
        return transactions.execute(() -> {
            Long actorId = activeAdminId(actorEmail);
            Product existing = locked(id);
            Product saved = productRepository.save(existing.withStock(stockQuantity));
            recordAdjustment(existing, stockQuantity, actorId);
            emitProductEvent("ProductUpdated", "product.updated", saved, existing);
            if (cache != null) {
                cache.evict(id);
            }
            return saved;
        });
    }

    public void delete(Long id) {
        transactions.execute(() -> {
            Product existing = locked(id);
            Product saved = productRepository.save(existing.inactive());
            emitProductEvent("ProductUpdated", "product.updated", saved, existing);
            if (cache != null) {
                cache.evict(id);
            }
            return null;
        });
    }

    private void emitProductEvent(String eventType, String routingKey, Product saved, Product previous) {
        if (outbox == null || saved == null || saved.id() == null) {
            return;
        }
        long ver = saved.version() == null ? 1L : saved.version() + 1L;
        outbox.enqueue(
                eventType,
                routingKey,
                "PRODUCT",
                String.valueOf(saved.id()),
                ver,
                Map.of(
                        "productId", saved.id(),
                        "sku", saved.sku(),
                        "name", saved.name(),
                        "price", saved.price(),
                        "stockQuantity", saved.stockQuantity(),
                        "status", saved.status().name()
                )
        );
        boolean crossedIntoLowStock = saved.status() == ProductStatus.ACTIVE
                && saved.stockQuantity() <= LOW_STOCK_THRESHOLD
                && (previous == null || saved.stockQuantity() < previous.stockQuantity());
        if (crossedIntoLowStock) {
            outbox.enqueue(
                    "StockBelowThreshold",
                    "inventory.low-stock",
                    "PRODUCT",
                    String.valueOf(saved.id()),
                    ver,
                    Map.of(
                            "productId", saved.id(),
                            "sku", saved.sku(),
                            "name", saved.name(),
                            "stockBefore", previous == null ? 0 : previous.stockQuantity(),
                            "stockAfter", saved.stockQuantity(),
                            "threshold", LOW_STOCK_THRESHOLD
                    )
            );
        }
    }

    private String normalizeDescription(String description) {
        return description == null ? "" : description.trim();
    }

    private String normalizeSku(String sku) {
        return sku.trim().toUpperCase(Locale.ROOT);
    }

    private Product locked(Long id) {
        return productRepository.findAllByIdsForUpdate(List.of(id)).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sản phẩm: " + id));
    }

    private void recordAdjustment(Product existing, int nextStock, Long actorId) {
        int difference = nextStock - existing.stockQuantity();
        if (difference != 0) inventory.record(existing.id(), null,
                difference > 0 ? "ADJUSTMENT_IN" : "ADJUSTMENT_OUT", difference,
                existing.stockQuantity(), nextStock, newReference("ADJ"), "Cập nhật sản phẩm", actorId);
    }

    private Long activeAdminId(String email) {
        return users.findByEmail(email.toLowerCase(Locale.ROOT))
                .filter(user -> user.role() == Role.ADMIN && user.status() == UserStatus.ACTIVE)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy ADMIN đang hoạt động"))
                .id();
    }

    private String newReference(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
    }
}
