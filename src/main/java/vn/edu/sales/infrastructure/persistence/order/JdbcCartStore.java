package vn.edu.sales.infrastructure.persistence.order;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.CartStore;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Repository
public class JdbcCartStore implements CartStore {
    private static final String SELECT = "SELECT p.id AS product_id,p.sku,p.name,p.price,p.stock_quantity," +
            "p.status,ci.quantity FROM cart_items ci JOIN products p ON p.id=ci.product_id " +
            "WHERE ci.user_id=? ORDER BY p.id";
    private static final RowMapper<Line> MAPPER = (rs, row) -> new Line(
            rs.getLong("product_id"), rs.getString("sku"), rs.getString("name"),
            rs.getBigDecimal("price"), rs.getInt("stock_quantity"), rs.getString("status"),
            rs.getInt("quantity"));
    private final JdbcTemplate jdbc;

    public JdbcCartStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public List<Line> findByUser(Long userId) { return jdbc.query(SELECT, MAPPER, userId); }

    @Override
    public List<Line> findByUserForUpdate(Long userId) {
        // Lock ONLY cart_items rows in deterministic ascending product_id order (no JOIN lock-order inversion),
        // AND retain the `FOR UPDATE` current-read quantities directly so MySQL InnoDB REPEATABLE READ
        // never serves deleted/stale cart_items from an earlier MVCC Read View snapshot!
        Map<Long, Integer> lockedQuantities = new LinkedHashMap<>();
        jdbc.query(
                "SELECT product_id, quantity FROM cart_items WHERE user_id=? ORDER BY product_id FOR UPDATE",
                rs -> {
                    lockedQuantities.put(rs.getLong("product_id"), rs.getInt("quantity"));
                },
                userId
        );
        if (lockedQuantities.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(lockedQuantities.size(), "?"));
        String productSql = "SELECT id, sku, name, price, stock_quantity, status FROM products WHERE id IN ("
                + placeholders + ") ORDER BY id";
        return jdbc.query(
                productSql,
                (rs, rowNum) -> {
                    long pid = rs.getLong("id");
                    return new Line(
                            pid,
                            rs.getString("sku"),
                            rs.getString("name"),
                            rs.getBigDecimal("price"),
                            rs.getInt("stock_quantity"),
                            rs.getString("status"),
                            lockedQuantities.get(pid)
                    );
                },
                lockedQuantities.keySet().toArray()
        );
    }

    @Override
    public void put(Long userId, Long productId, int quantity) {
        jdbc.update(
                "INSERT INTO cart_items(user_id,product_id,quantity,updated_at) VALUES(?,?,?,CURRENT_TIMESTAMP) " +
                "ON DUPLICATE KEY UPDATE quantity=VALUES(quantity), updated_at=CURRENT_TIMESTAMP",
                userId, productId, quantity);
    }

    @Override
    public void remove(Long userId, Long productId) {
        jdbc.update("DELETE FROM cart_items WHERE user_id=? AND product_id=?", userId, productId);
    }

    @Override
    public void clear(Long userId) { jdbc.update("DELETE FROM cart_items WHERE user_id=?", userId); }
}
