package vn.edu.sales.infrastructure.persistence;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.AdminDashboardQueryService;
import vn.edu.sales.application.service.CartService;
import vn.edu.sales.application.service.OrderQueryService;
import vn.edu.sales.application.service.ProductQueryService;
import vn.edu.sales.application.service.ProductService;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:cluster-primary-db;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "app.datasource.replica.url=jdbc:h2:mem:cluster-replica-db;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.cache.product.enabled=false"
})
class ReadWriteRoutingDataSourceIT {

    @Autowired @Qualifier("primaryDataSource") DataSource primaryDataSource;
    @Autowired @Qualifier("replicaDataSource") DataSource replicaDataSource;

    @Autowired ProductQueryService productQueryService;
    @Autowired ProductService productService;
    @Autowired OrderQueryService orderQueryService;
    @Autowired AdminDashboardQueryService dashboardQueryService;
    @Autowired CartService cartService;
    @Autowired UserRepository users;
    @Autowired ProductReadCache productCache;

    private JdbcTemplate primaryJdbc;
    private JdbcTemplate replicaJdbc;

    @BeforeEach
    void setUp() {
        primaryJdbc = new JdbcTemplate(primaryDataSource);
        replicaJdbc = new JdbcTemplate(replicaDataSource);

        // Initialize JPA base tables on the distinct in-memory REPLICA database
        replicaJdbc.execute("""
                CREATE TABLE IF NOT EXISTS users (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    email VARCHAR(150) NOT NULL UNIQUE,
                    password_hash VARCHAR(255) NOT NULL,
                    full_name VARCHAR(120) NOT NULL,
                    role VARCHAR(20) NOT NULL,
                    status VARCHAR(20) NOT NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        replicaJdbc.execute("""
                CREATE TABLE IF NOT EXISTS products (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    sku VARCHAR(64) NOT NULL UNIQUE,
                    name VARCHAR(200) NOT NULL,
                    description VARCHAR(2000),
                    price DECIMAL(15,2) NOT NULL,
                    stock_quantity INT NOT NULL,
                    status VARCHAR(20) NOT NULL,
                    version BIGINT DEFAULT 0,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        replicaJdbc.execute("""
                CREATE TABLE IF NOT EXISTS orders (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    order_code VARCHAR(32) NOT NULL UNIQUE,
                    user_id BIGINT NOT NULL,
                    recipient_name VARCHAR(120) NOT NULL,
                    recipient_phone VARCHAR(30) NOT NULL,
                    shipping_address VARCHAR(500) NOT NULL,
                    status VARCHAR(20) NOT NULL,
                    total_amount DECIMAL(15,2) NOT NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (user_id) REFERENCES users(id)
                )
                """);
        replicaJdbc.execute("""
                CREATE TABLE IF NOT EXISTS order_items (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    order_id BIGINT NOT NULL,
                    product_id BIGINT NOT NULL,
                    product_name VARCHAR(200) NOT NULL,
                    unit_price DECIMAL(15,2) NOT NULL,
                    quantity INT NOT NULL,
                    line_total DECIMAL(15,2) NOT NULL,
                    FOREIGN KEY (order_id) REFERENCES orders(id),
                    FOREIGN KEY (product_id) REFERENCES products(id)
                )
                """);
        new ResourceDatabasePopulator(new ClassPathResource("schema-h2.sql")).execute(replicaDataSource);

        List<String> tables = List.of("order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users");
        for (String table : tables) {
            primaryJdbc.update("DELETE FROM " + table);
            replicaJdbc.update("DELETE FROM " + table);
        }
        productCache.clear();
    }

    @Test
    void readOnlyQueriesRouteToReplicaWhileWritesAndLocksStayOnPrimaryImmuneToReplicationLag() {
        // 1. Seed a product and an order ONLY on REPLICA (absent from PRIMARY)
        replicaJdbc.update("""
                INSERT INTO users(id, email, password_hash, full_name, role, status)
                VALUES (901, 'rep-user@example.test', 'hash', 'Replica User', 'CUSTOMER', 'ACTIVE')
                """);
        replicaJdbc.update("""
                INSERT INTO products(id, sku, name, description, price, stock_quantity, status, version)
                VALUES (501, 'REPLICA-ONLY-SKU', 'Replica Marker Product', 'From replica', 150000.00, 12, 'ACTIVE', 0)
                """);
        replicaJdbc.update("""
                INSERT INTO orders(id, order_code, user_id, recipient_name, recipient_phone, shipping_address, status, total_amount, created_at, updated_at)
                VALUES (701, 'ORD-REPLICA-1', 901, 'Rep Buyer', '0900000000', 'Hanoi', 'COMPLETED', 450000.00, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """);
        replicaJdbc.update("""
                INSERT INTO order_items(id, order_id, product_id, product_name, unit_price, quantity, line_total)
                VALUES (801, 701, 501, 'Replica Marker Product', 150000.00, 3, 450000.00)
                """);

        // Verify PRIMARY is completely empty before running read queries
        assertThat(primaryJdbc.queryForObject("SELECT COUNT(*) FROM products", Integer.class)).isZero();
        assertThat(primaryJdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isZero();

        // Read-only queries MUST hit REPLICA and observe replica-seeded rows
        var catalogPage = productQueryService.search("", 0, 10);
        assertThat(catalogPage.items()).extracting(Product::sku).containsExactly("REPLICA-ONLY-SKU");
        assertThat(productQueryService.getById(501L).name()).isEqualTo("Replica Marker Product");

        var orderPage = orderQueryService.findMine(901L, 0, 10);
        assertThat(orderPage.items()).extracting(Order::orderCode).containsExactly("ORD-REPLICA-1");

        var summary = dashboardQueryService.getSummary();
        assertThat(summary.totalActiveProducts()).isEqualTo(1L);
        assertThat(summary.completedRevenue()).isEqualByComparingTo("450000.00");

        // 2. Execute write + cart + checkout flow while REPLICA lags behind (does NOT have PRIMARY rows!)
        users.save(new User(null, "admin-primary@example.test", "hash", "Primary Admin", Role.ADMIN, UserStatus.ACTIVE, null));
        users.save(new User(null, "buyer-primary@example.test", "hash", "Primary Buyer", Role.CUSTOMER, UserStatus.ACTIVE, null));

        Product primaryProduct = productService.create(
                "admin-primary@example.test", "PRIMARY-SKU-01", "Primary Write Product",
                "Written to primary", new BigDecimal("200000.00"), 10);

        // Confirm write went strictly to PRIMARY and did NOT touch REPLICA
        assertThat(primaryJdbc.queryForObject(
                "SELECT COUNT(*) FROM products WHERE sku = 'PRIMARY-SKU-01'", Integer.class)).isEqualTo(1);
        assertThat(replicaJdbc.queryForObject(
                "SELECT COUNT(*) FROM products WHERE sku = 'PRIMARY-SKU-01'", Integer.class)).isZero();

        // Cart put + checkout MUST stay on PRIMARY (joining outer write transaction), succeeding cleanly
        // with zero oversell despite REPLICA not yet having PRIMARY-SKU-01 (simulated replication lag!).
        cartService.put("buyer-primary@example.test", primaryProduct.id(), 3);
        Order createdOrder = cartService.checkout("buyer-primary@example.test", "Primary Buyer", "0912345678", "144 Xuan Thuy");

        assertThat(createdOrder.totalAmount()).isEqualByComparingTo("600000.00");
        assertThat(primaryJdbc.queryForObject(
                "SELECT stock_quantity FROM products WHERE id = ?", Integer.class, primaryProduct.id())).isEqualTo(7);
        assertThat(replicaJdbc.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE order_code = ?", Integer.class, createdOrder.orderCode())).isZero();
    }
}
