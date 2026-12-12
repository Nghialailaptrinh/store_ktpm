package vn.edu.sales.infrastructure.persistence.job;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.ReportDataReadPort;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.infrastructure.persistence.ReplicaHealthMonitor;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Supplier;

@Repository
public class JdbcReportDataReadAdapter implements ReportDataReadPort {
    private final JdbcTemplate jdbc;
    private final ReplicaHealthMonitor replicaMonitor;

    @Autowired
    public JdbcReportDataReadAdapter(
            JdbcTemplate jdbc,
            @Autowired(required = false) ReplicaHealthMonitor replicaMonitor
    ) {
        this.jdbc = jdbc;
        this.replicaMonitor = replicaMonitor;
    }

    @Override
    public String buildRevenueReportCsv() {
        return runEventualRead(() -> {
            StringBuilder sb = new StringBuilder("date,totalOrders,completedOrders,cancelledOrders,completedRevenue\n");
            jdbc.query("""
                    SELECT CAST(created_at AS DATE) AS order_day,
                           COUNT(*) AS total_orders,
                           SUM(CASE WHEN status = 'COMPLETED' THEN 1 ELSE 0 END) AS completed_orders,
                           SUM(CASE WHEN status = 'CANCELLED' THEN 1 ELSE 0 END) AS cancelled_orders,
                           COALESCE(SUM(CASE WHEN status = 'COMPLETED' THEN total_amount ELSE 0 END), 0) AS completed_revenue
                    FROM orders
                    GROUP BY CAST(created_at AS DATE)
                    ORDER BY order_day DESC
                    """,
                    rs -> {
                        sb.append(rs.getString("order_day")).append(',')
                                .append(rs.getLong("total_orders")).append(',')
                                .append(rs.getLong("completed_orders")).append(',')
                                .append(rs.getLong("cancelled_orders")).append(',')
                                .append(rs.getBigDecimal("completed_revenue").toPlainString()).append('\n');
                    }
            );
            return sb.toString();
        });
    }

    @Override
    public String buildOrdersReportCsv(int maxRows) {
        return runEventualRead(() -> {
            StringBuilder sb = new StringBuilder("orderId,orderCode,userId,status,totalAmount,createdAt\n");
            jdbc.query("""
                    SELECT id, order_code, user_id, status, total_amount, created_at
                    FROM orders
                    ORDER BY created_at DESC, id DESC
                    LIMIT ?
                    """,
                    rs -> {
                        sb.append(rs.getLong("id")).append(',')
                                .append(csv(rs.getString("order_code"))).append(',')
                                .append(rs.getLong("user_id")).append(',')
                                .append(rs.getString("status")).append(',')
                                .append(rs.getBigDecimal("total_amount").toPlainString()).append(',')
                                .append(rs.getTimestamp("created_at").toInstant()).append('\n');
                    },
                    Math.max(1, maxRows)
            );
            return sb.toString();
        });
    }

    @Override
    public String buildInventoryReportCsv() {
        return runEventualRead(() -> {
            StringBuilder sb = new StringBuilder("productId,sku,name,status,stockQuantity,unitPrice,stockValue\n");
            jdbc.query("""
                    SELECT id, sku, name, status, stock_quantity, price
                    FROM products
                    ORDER BY stock_quantity ASC, id ASC
                    """,
                    rs -> {
                        int qty = rs.getInt("stock_quantity");
                        BigDecimal price = rs.getBigDecimal("price");
                        BigDecimal val = price.multiply(BigDecimal.valueOf(qty));
                        sb.append(rs.getLong("id")).append(',')
                                .append(csv(rs.getString("sku"))).append(',')
                                .append(csv(rs.getString("name"))).append(',')
                                .append(rs.getString("status")).append(',')
                                .append(qty).append(',')
                                .append(price.toPlainString()).append(',')
                                .append(val.toPlainString()).append('\n');
                    }
            );
            return sb.toString();
        });
    }

    @Override
    public String buildTopProductsReportCsv(int topLimit) {
        return runEventualRead(() -> {
            StringBuilder sb = new StringBuilder("productId,productName,unitsSold,grossRevenue\n");
            jdbc.query("""
                    SELECT oi.product_id,
                           MAX(oi.product_name) AS product_name,
                           SUM(oi.quantity) AS units_sold,
                           SUM(oi.unit_price * oi.quantity) AS gross_revenue
                    FROM order_items oi
                    JOIN orders o ON o.id = oi.order_id
                    WHERE o.status <> 'CANCELLED'
                    GROUP BY oi.product_id
                    ORDER BY units_sold DESC, gross_revenue DESC
                    LIMIT ?
                    """,
                    rs -> {
                        sb.append(rs.getLong("product_id")).append(',')
                                .append(csv(rs.getString("product_name"))).append(',')
                                .append(rs.getLong("units_sold")).append(',')
                                .append(rs.getBigDecimal("gross_revenue").toPlainString()).append('\n');
                    },
                    Math.max(1, topLimit)
            );
            return sb.toString();
        });
    }

    @Override
    public String buildOrderInvoiceText(Long orderId) {
        List<String> header = jdbc.query("""
                SELECT order_code, recipient_name, shipping_address, status, total_amount, created_at
                FROM orders WHERE id = ?
                """,
                (rs, rowNum) -> "INVOICE FOR ORDER " + rs.getString("order_code") + "\n"
                        + "Recipient: " + rs.getString("recipient_name") + "\n"
                        + "Address: " + rs.getString("shipping_address") + "\n"
                        + "Status: " + rs.getString("status") + "\n"
                        + "Total Amount (VND): " + rs.getBigDecimal("total_amount").toPlainString() + "\n"
                        + "Created At: " + rs.getTimestamp("created_at").toInstant() + "\n",
                orderId
        );
        if (header.isEmpty()) {
            throw new ResourceNotFoundException("Không tìm thấy đơn hàng để tạo hóa đơn: " + orderId);
        }
        StringBuilder sb = new StringBuilder(header.get(0)).append("\nItems:\n");
        jdbc.query("""
                SELECT product_name, quantity, unit_price
                FROM order_items WHERE order_id = ? ORDER BY id ASC
                """,
                rs -> {
                    sb.append("- ").append(rs.getString("product_name"))
                            .append(" x ").append(rs.getInt("quantity"))
                            .append(" @ ").append(rs.getBigDecimal("unit_price").toPlainString())
                            .append(" VND\n");
                },
                orderId
        );
        return sb.toString();
    }

    private <T> T runEventualRead(Supplier<T> readOp) {
        if (replicaMonitor != null) {
            return replicaMonitor.executeEventualRead(readOp);
        }
        return readOp.get();
    }

    private static String csv(String s) {
        if (s == null) {
            return "";
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }
}
