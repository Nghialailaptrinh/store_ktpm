package vn.edu.sales.infrastructure.persistence.product;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.InventoryStore;

import vn.edu.sales.application.port.out.InventoryHistory;
import org.springframework.jdbc.core.RowMapper;
import java.util.List;

@Repository
public class JdbcInventoryStore implements InventoryStore, InventoryHistory {
    private final JdbcTemplate jdbc;

    public JdbcInventoryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void record(Long productId, Long orderId, String type, int quantityChange, int stockBefore,
                       int stockAfter, String referenceCode, String note, Long actorUserId) {
        jdbc.update("INSERT INTO inventory_movements(product_id,order_id,movement_type,quantity_change," +
                        "stock_before,stock_after,reference_code,note,created_by_user_id) VALUES(?,?,?,?,?,?,?,?,?)",
                productId, orderId, type, quantityChange, stockBefore, stockAfter, referenceCode, note, actorUserId);
    }

    @Override
    public List<Movement> byProduct(Long productId) {
        return jdbc.query(SELECT_MOVEMENTS + " WHERE product_id=? ORDER BY created_at,id", MAPPER, productId);
    }

    @Override
    public Movement byReference(Long productId, String reference) {
        return jdbc.queryForObject(SELECT_MOVEMENTS + " WHERE product_id=? AND reference_code=?",
                MAPPER, productId, reference);
    }

    @Override
    public Page page(Long productId, int page, int size, String type) {
        String where = type == null ? " WHERE product_id=?" : " WHERE product_id=? AND movement_type=?";
        Object[] filter = type == null ? new Object[]{productId} : new Object[]{productId, type};
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM inventory_movements" + where, Long.class, filter);
        long offset = (long) page * size;
        Object[] args = type == null ? new Object[]{productId, size, offset} : new Object[]{productId, type, size, offset};
        var items = jdbc.query(SELECT_MOVEMENTS + where + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",
                MAPPER, args);
        return new Page(items, page, size, total, (total + size - 1) / size);
    }

    private static final String SELECT_MOVEMENTS = "SELECT id,product_id,order_id,movement_type,quantity_change,"
            + "stock_before,stock_after,reference_code,note,created_by_user_id,created_at FROM inventory_movements";
    private static final RowMapper<Movement> MAPPER = (rs, row) -> new Movement(
                rs.getLong("id"), rs.getLong("product_id"), rs.getObject("order_id", Long.class),
                rs.getString("movement_type"), rs.getInt("quantity_change"), rs.getInt("stock_before"),
                rs.getInt("stock_after"), rs.getString("reference_code"), rs.getString("note"),
                rs.getObject("created_by_user_id", Long.class), rs.getTimestamp("created_at").toLocalDateTime());
}
