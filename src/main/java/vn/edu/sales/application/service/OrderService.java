package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.*;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.*;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

public class OrderService {
    private static final int LOW_STOCK_THRESHOLD = 5;

    private final OrderRepository orderRepository;
    private final ProductRepository productRepository;
    private final UserRepository userRepository;
    private final TransactionRunner transactionRunner;
    private final InventoryStore inventory;
    private final OrderSearchStore orderSearchStore;
    private final OrderQueryService orderQueryService;
    private final ProductReadCache productCache;
    private final DomainEventOutboxPort outbox;

    public OrderService(OrderRepository orderRepository, ProductRepository productRepository,
                        UserRepository userRepository, TransactionRunner transactionRunner,
                        InventoryStore inventory, OrderSearchStore orderSearchStore) {
        this(orderRepository, productRepository, userRepository, transactionRunner,
                inventory, orderSearchStore, (OrderQueryService) null, null, null);
    }

    public OrderService(OrderRepository orderRepository, ProductRepository productRepository,
                        UserRepository userRepository, TransactionRunner transactionRunner,
                        InventoryStore inventory, OrderSearchStore orderSearchStore,
                        OrderReadStore orderReadStore) {
        this(orderRepository, productRepository, userRepository, transactionRunner,
                inventory, orderSearchStore,
                orderReadStore != null ? new OrderQueryService(orderReadStore) : null, null, null);
    }

    public OrderService(OrderRepository orderRepository, ProductRepository productRepository,
                        UserRepository userRepository, TransactionRunner transactionRunner,
                        InventoryStore inventory, OrderSearchStore orderSearchStore,
                        OrderQueryService orderQueryService, ProductReadCache productCache) {
        this(orderRepository, productRepository, userRepository, transactionRunner,
                inventory, orderSearchStore, orderQueryService, productCache, null);
    }

    public OrderService(OrderRepository orderRepository, ProductRepository productRepository,
                        UserRepository userRepository, TransactionRunner transactionRunner,
                        InventoryStore inventory, OrderSearchStore orderSearchStore,
                        OrderQueryService orderQueryService, ProductReadCache productCache,
                        DomainEventOutboxPort outbox) {
        this.orderRepository = orderRepository;
        this.productRepository = productRepository;
        this.userRepository = userRepository;
        this.transactionRunner = transactionRunner;
        this.inventory = inventory;
        this.orderSearchStore = orderSearchStore;
        this.orderQueryService = orderQueryService;
        this.productCache = productCache;
        this.outbox = outbox;
    }

    public Order create(String customerEmail, String recipientName, String recipientPhone,
                        String shippingAddress, List<CreateLine> lines) {
        if (lines == null || lines.isEmpty()) throw new IllegalArgumentException("Đơn hàng phải có sản phẩm");
        if (lines.stream().anyMatch(line -> line == null || line.productId() == null || line.quantity() < 1))
            throw new IllegalArgumentException("Sản phẩm và số lượng trong đơn hàng không hợp lệ");
        Set<Long> uniqueIds = lines.stream().map(CreateLine::productId).collect(Collectors.toSet());
        if (uniqueIds.size() != lines.size()) throw new IllegalArgumentException("Không được lặp sản phẩm trong đơn hàng");

        return transactionRunner.execute(() -> {
            User user = activeUser(customerEmail);
            List<Long> ids = uniqueIds.stream().sorted().toList();
            Map<Long, Product> products = productRepository.findAllByIdsForUpdate(ids).stream()
                    .collect(Collectors.toMap(Product::id, Function.identity()));
            List<Product> changedProducts = new ArrayList<>();
            List<OrderItem> items = new ArrayList<>();

            for (CreateLine line : lines) {
                if (line.quantity() <= 0) throw new IllegalArgumentException("Số lượng phải lớn hơn 0");
                Product product = products.get(line.productId());
                if (product == null || product.status() != ProductStatus.ACTIVE) {
                    throw new ResourceNotFoundException("Không tìm thấy sản phẩm: " + line.productId());
                }
                if (product.stockQuantity() < line.quantity()) {
                    throw new BusinessConflictException("Không đủ tồn kho cho sản phẩm: " + product.name());
                }
                changedProducts.add(product.withStock(product.stockQuantity() - line.quantity()));
                items.add(new OrderItem(null, product.id(), product.name(), product.price(),
                        line.quantity(), product.price().multiply(BigDecimal.valueOf(line.quantity()))));
            }

            BigDecimal total = items.stream().map(OrderItem::lineTotal).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (total.compareTo(new BigDecimal("9999999999999.99")) > 0)
                throw new BusinessConflictException("Tổng tiền vượt giới hạn đơn hàng");
            productRepository.saveAll(changedProducts);
            Order saved = orderRepository.save(new Order(null, newOrderCode(), user.id(), recipientName,
                    recipientPhone, shippingAddress, OrderStatus.PENDING, null, null, null, items));
            for (CreateLine line : lines) {
                Product product = products.get(line.productId());
                int stockAfter = product.stockQuantity() - line.quantity();
                inventory.record(product.id(), saved.id(), "SALE", -line.quantity(), product.stockQuantity(),
                        stockAfter, saved.orderCode() + "-SALE-" + product.id(),
                        "Đặt hàng", user.id());
                if (outbox != null && stockAfter <= LOW_STOCK_THRESHOLD) {
                    long pVer = (product.version() == null ? 0L : product.version()) + 1L;
                    outbox.enqueue(
                            "StockBelowThreshold",
                            "inventory.low-stock",
                            "PRODUCT",
                            String.valueOf(product.id()),
                            pVer,
                            Map.of(
                                    "productId", product.id(),
                                    "sku", product.sku(),
                                    "name", product.name(),
                                    "stockBefore", product.stockQuantity(),
                                    "stockAfter", stockAfter,
                                    "threshold", LOW_STOCK_THRESHOLD
                            )
                    );
                }
            }
            if (outbox != null) {
                outbox.enqueue(
                        "OrderCreated",
                        "order.created",
                        "ORDER",
                        String.valueOf(saved.id()),
                        statusVersion(saved.status()),
                        orderEventPayload(saved, null)
                );
            }
            if (productCache != null) {
                productCache.evictAll(ids);
            }
            return saved;
        });
    }

    public OrderPage searchMine(String email, OrderStatus status, String code, int page, int size) {
        return search(activeUser(email).id(), status, code, page, size);
    }

    private User activeUser(String email) {
        User user = userRepository.findByEmail(email.toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy khách hàng"));

        if (user.status() != UserStatus.ACTIVE) {
            throw new BusinessConflictException("Tài khoản khách hàng không ở trạng thái hoạt động");
        }

        return user;
    }

    private String newOrderCode() {
        return "ORD-" + UUID.randomUUID().toString().replace("-", "")
                            .substring(0, 12).toUpperCase(Locale.ROOT);
    }

    private OrderPage search(Long userId, OrderStatus status, String code, int page, int size) {
        if (page < 0 || size < 1 || size > 100)
            throw new IllegalArgumentException("page phải >= 0 và size trong khoảng 1-100");
        String normalizedCode = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        if (normalizedCode.length() > 32) throw new IllegalArgumentException("Mã đơn hàng quá dài");
        if (orderQueryService != null) {
            return userId != null
                    ? orderQueryService.findMine(userId, status, normalizedCode, page, size)
                    : orderQueryService.findAll(status, normalizedCode, page, size);
        }
        OrderSearchStore.Result result = orderSearchStore.search(userId, status, normalizedCode, page, size);
        List<Order> items = result.orderIds().stream().map(id -> orderRepository.findById(id).orElseThrow()).toList();
        int totalPages = result.totalElements() == 0 ? 0 : (int) ((result.totalElements() + size - 1) / size);
        return new OrderPage(items, page, size, result.totalElements(), totalPages);
    }

    public Order getMineById(String customerEmail, Long id) {
        User user = activeUser(customerEmail);
        return orderRepository.findById(id).filter(order -> order.userId().equals(user.id()))
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + id));
    }

    public Order getAdminById(Long id) {
        return orderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + id));
    }

    public Order cancelMine(String customerEmail, Long id) {
        return transactionRunner.execute(() -> {
            User user = activeUser(customerEmail);
            Order order = orderRepository.findByIdForUpdate(id)
                    .filter(found -> found.userId().equals(user.id()))
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + id));
            if (order.status() != OrderStatus.PENDING)
                throw new BusinessConflictException("Khách hàng chỉ được hủy đơn đang PENDING");
            return changeStatusLocked(order, OrderStatus.CANCELLED, user.id());
        });
    }

    public OrderPage searchAll(OrderStatus status, String code, int page, int size) {
        return search(null, status, code, page, size);
    }

    public Order changeStatus(String actorEmail, Long id, OrderStatus nextStatus) {
        return transactionRunner.execute(() -> {
            User actor = userRepository.findByEmail(actorEmail.toLowerCase(Locale.ROOT))
                    .filter(user -> user.role() == Role.ADMIN && user.status() == UserStatus.ACTIVE)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy ADMIN đang hoạt động"));
            Order order = orderRepository.findByIdForUpdate(id)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + id));
            return changeStatusLocked(order, nextStatus, actor.id());
        });
    }

    private Order changeStatusLocked(Order order, OrderStatus nextStatus, Long actorUserId) {
        if (order.status() == nextStatus) return order;
        OrderStatus previous = order.status();
        validateTransition(previous, nextStatus);
        if (nextStatus == OrderStatus.CANCELLED) {
            restoreStock(order, actorUserId);
        }
        Order updated = orderRepository.save(order.withStatus(nextStatus));
        if (outbox != null) {
            long version = statusVersion(nextStatus);
            Map<String, Object> payload = orderEventPayload(updated, previous);
            if (nextStatus == OrderStatus.CANCELLED) {
                outbox.enqueue("OrderCancelled", "order.cancelled", "ORDER", String.valueOf(updated.id()), version, payload);
            } else if (nextStatus == OrderStatus.COMPLETED) {
                outbox.enqueue("OrderCompleted", "order.completed", "ORDER", String.valueOf(updated.id()), version, payload);
            } else if (nextStatus == OrderStatus.SHIPPING || nextStatus == OrderStatus.CONFIRMED) {
                outbox.enqueue("ShipmentStatusChanged", "shipping.status-changed", "ORDER", String.valueOf(updated.id()), version, payload);
            }
        }
        return updated;
    }

    private static long statusVersion(OrderStatus status) {
        return switch (status) {
            case PENDING -> 1L;
            case CONFIRMED -> 2L;
            case SHIPPING -> 3L;
            case COMPLETED -> 4L;
            case CANCELLED -> 5L;
        };
    }

    private static Map<String, Object> orderEventPayload(Order order, OrderStatus previousStatus) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("orderId", order.id());
        map.put("orderCode", order.orderCode());
        map.put("userId", order.userId());
        if (previousStatus != null) {
            map.put("previousStatus", previousStatus.name());
        }
        map.put("status", order.status().name());
        map.put("totalAmount", order.totalAmount());
        if (order.createdAt() != null) {
            map.put("salesDate", order.createdAt().toLocalDate().toString());
        }
        map.put("itemCount", order.items().size());
        List<Map<String, Object>> lineMaps = order.items().stream().map(it -> {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("productId", it.productId());
            lm.put("productName", it.productName());
            lm.put("unitPrice", it.unitPrice());
            lm.put("quantity", it.quantity());
            lm.put("lineTotal", it.lineTotal());
            return lm;
        }).toList();
        map.put("items", lineMaps);
        return map;
    }

    private void validateTransition(OrderStatus current, OrderStatus next) {
        boolean allowed = switch (current) {
            case PENDING -> next == OrderStatus.CONFIRMED || next == OrderStatus.CANCELLED;
            case CONFIRMED -> next == OrderStatus.SHIPPING || next == OrderStatus.CANCELLED;
            case SHIPPING -> next == OrderStatus.COMPLETED;
            case COMPLETED, CANCELLED -> false;
        };
        if (!allowed) throw new BusinessConflictException("Không thể chuyển trạng thái từ " + current + " sang " + next);
    }
    private void restoreStock(Order order, Long actorUserId) {
        List<Long> ids = order.items().stream().map(OrderItem::productId).sorted().toList();
        Map<Long, Product> products = productRepository.findAllByIdsForUpdate(ids).stream()
                .collect(Collectors.toMap(Product::id, Function.identity()));
        List<Product> changed = order.items().stream().map(item -> {
            Product product = products.get(item.productId());
            if (product == null) throw new BusinessConflictException("Không thể hoàn kho sản phẩm: " + item.productId());
            long restored = (long) product.stockQuantity() + item.quantity();
            if (restored > Integer.MAX_VALUE)
                throw new BusinessConflictException("Tồn kho sau hoàn trả vượt giới hạn");
            return product.withStock((int) restored);
        }).toList();
        productRepository.saveAll(changed);
        for (OrderItem item : order.items()) {
            Product before = products.get(item.productId());
            inventory.record(before.id(), order.id(), "SALE_REVERSAL", item.quantity(), before.stockQuantity(),
                    before.stockQuantity() + item.quantity(), order.orderCode() + "-REVERSAL-" + before.id(),
                    "Hủy đơn hàng", actorUserId);
        }
        if (productCache != null) {
            productCache.evictAll(ids);
        }
    }


    public record CreateLine(Long productId, int quantity) {
    }

    public record OrderPage(List<Order> items, int page, int size, long totalElements, int totalPages) {}
}
