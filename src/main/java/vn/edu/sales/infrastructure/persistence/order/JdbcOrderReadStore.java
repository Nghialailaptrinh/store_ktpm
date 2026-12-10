package vn.edu.sales.infrastructure.persistence.order;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.OrderReadStore;
import vn.edu.sales.application.service.OrderService;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.OrderItem;
import vn.edu.sales.domain.model.OrderStatus;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;

@Repository
public class JdbcOrderReadStore implements OrderReadStore {
    private final JdbcTemplate jdbc;

    public JdbcOrderReadStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Strong consistency (PRIMARY): order history must immediately reflect newly placed or cancelled
     * orders even when Read Replica lags behind Primary (F04.3.1).
     */
    @Override
    public OrderService.OrderPage findPage(Long userId, OrderStatus status, String code, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("page phải >= 0 và size trong khoảng 1-100");
        }
        String normalizedCode = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        if (normalizedCode.length() > 32) {
            throw new IllegalArgumentException("Mã đơn hàng quá dài");
        }

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>(4);
        if (userId != null) {
            where.append(" AND user_id = ?");
            params.add(userId);
        }
        if (status != null) {
            where.append(" AND status = ?");
            params.add(status.name());
        }
        if (!normalizedCode.isEmpty()) {
            where.append(" AND order_code LIKE ?");
            params.add("%" + normalizedCode + "%");
        }

        Long totalBoxed = jdbc.queryForObject("SELECT COUNT(*) FROM orders" + where, Long.class, params.toArray());
        long totalElements = totalBoxed == null ? 0L : totalBoxed;
        int totalPages = totalElements == 0 ? 0 : (int) ((totalElements + size - 1) / size);
        if (totalElements == 0 || (long) page * size >= totalElements) {
            return new OrderService.OrderPage(List.of(), page, size, totalElements, totalPages);
        }

        List<Object> pageParams = new ArrayList<>(params.size() + 2);
        pageParams.addAll(params);
        pageParams.add(size);
        pageParams.add((long) page * size);

        String pageSql = "SELECT id, order_code, user_id, recipient_name, recipient_phone, shipping_address, " +
                "status, total_amount, created_at, updated_at FROM orders" + where +
                " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?";

        List<OrderHeaderRow> headers = jdbc.query(pageSql, (rs, rowNum) -> new OrderHeaderRow(
                rs.getLong("id"),
                rs.getString("order_code"),
                rs.getLong("user_id"),
                rs.getString("recipient_name"),
                rs.getString("recipient_phone"),
                rs.getString("shipping_address"),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getBigDecimal("total_amount"),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        ), pageParams.toArray());

        return new OrderService.OrderPage(attachItems(headers), page, size, totalElements, totalPages);
    }

    @Override
    public List<Order> findByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        String sql = "SELECT id, order_code, user_id, recipient_name, recipient_phone, shipping_address, " +
                "status, total_amount, created_at, updated_at FROM orders WHERE id IN (" + placeholders + ")";
        List<OrderHeaderRow> fetched = jdbc.query(sql, (rs, rowNum) -> new OrderHeaderRow(
                rs.getLong("id"),
                rs.getString("order_code"),
                rs.getLong("user_id"),
                rs.getString("recipient_name"),
                rs.getString("recipient_phone"),
                rs.getString("shipping_address"),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getBigDecimal("total_amount"),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        ), ids.toArray());

        Map<Long, Order> byId = new HashMap<>(fetched.size());
        for (Order order : attachItems(fetched)) {
            byId.put(order.id(), order);
        }
        List<Order> ordered = new ArrayList<>(ids.size());
        for (Long id : ids) {
            Order found = byId.get(id);
            if (found != null) {
                ordered.add(found);
            }
        }
        return ordered;
    }

    private List<Order> attachItems(List<OrderHeaderRow> headers) {
        if (headers.isEmpty()) {
            return List.of();
        }
        List<Long> orderIds = headers.stream().map(OrderHeaderRow::id).toList();
        String placeholders = String.join(",", Collections.nCopies(orderIds.size(), "?"));
        String itemSql = "SELECT id, order_id, product_id, product_name, unit_price, quantity " +
                "FROM order_items WHERE order_id IN (" + placeholders + ") ORDER BY order_id ASC, id ASC";

        Map<Long, List<OrderItem>> itemsByOrder = new HashMap<>(orderIds.size());
        jdbc.query(itemSql, rs -> {
            long orderId = rs.getLong("order_id");
            BigDecimal unitPrice = rs.getBigDecimal("unit_price");
            int quantity = rs.getInt("quantity");
            OrderItem item = new OrderItem(
                    rs.getLong("id"),
                    rs.getLong("product_id"),
                    rs.getString("product_name"),
                    unitPrice,
                    quantity,
                    unitPrice.multiply(BigDecimal.valueOf(quantity))
            );
            itemsByOrder.computeIfAbsent(orderId, k -> new ArrayList<>()).add(item);
        }, orderIds.toArray());

        List<Order> orders = new ArrayList<>(headers.size());
        for (OrderHeaderRow h : headers) {
            List<OrderItem> items = itemsByOrder.getOrDefault(h.id(), List.of());
            if (items.isEmpty()) {
                continue;
            }
            orders.add(new Order(
                    h.id(), h.orderCode(), h.userId(), h.recipientName(), h.recipientPhone(),
                    h.shippingAddress(), h.status(), h.totalAmount(), h.createdAt(), h.updatedAt(), items
            ));
        }
        return orders;
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private record OrderHeaderRow(
            Long id, String orderCode, Long userId, String recipientName, String recipientPhone,
            String shippingAddress, OrderStatus status, BigDecimal totalAmount,
            LocalDateTime createdAt, LocalDateTime updatedAt
    ) {
    }
}
