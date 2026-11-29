package vn.edu.sales.infrastructure.persistence.order;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.OrderSearchStore;
import vn.edu.sales.domain.model.OrderStatus;

import java.util.ArrayList;
import java.util.List;

@Repository
public class JdbcOrderSearchStore implements OrderSearchStore {
    private final JdbcTemplate jdbc;

    public JdbcOrderSearchStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Result search(Long customerUserId, OrderStatus status, String code, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("page phải >= 0, size từ 1 đến 100");
        }
        String query = code == null ? "" : code.trim();
        StringBuilder where = new StringBuilder(" FROM orders WHERE 1=1");
        List<Object> filters = new ArrayList<>(4);
        if (customerUserId != null) {
            where.append(" AND user_id = ?");
            filters.add(customerUserId);
        }
        if (status != null) {
            where.append(" AND status = ?");
            filters.add(status.name());
        }
        if (!query.isEmpty()) {
            where.append(" AND order_code LIKE ?");
            filters.add("%" + query + "%");
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*)" + where, Long.class, filters.toArray());
        long totalElements = total == null ? 0L : total;
        if (totalElements == 0 || (long) page * size >= totalElements) {
            return new Result(List.of(), totalElements);
        }

        List<Object> pageArgs = new ArrayList<>(filters.size() + 2);
        pageArgs.addAll(filters);
        pageArgs.add(size);
        pageArgs.add((long) page * size);
        List<Long> ids = jdbc.query(
                "SELECT id" + where + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                (rs, row) -> rs.getLong(1),
                pageArgs.toArray()
        );
        return new Result(ids, totalElements);
    }
}
