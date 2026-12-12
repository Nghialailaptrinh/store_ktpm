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
import vn.edu.sales.application.port.out.RuntimeTelemetryPort;
import vn.edu.sales.application.port.out.TransactionRunner;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies F04 Consistency-Aware Read/Write Splitting & Replica Fail-Safe Logic
 * (Note: tests routing policy & per-pool SQL counters against two isolated H2 schemas;
 * real MySQL GTID replication is tested separately via Docker Compose cluster verification).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:cluster-primary-db;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "app.datasource.replica.url=jdbc:h2:mem:cluster-replica-db;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "app.datasource.cluster-required=true",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.cache.product.enabled=true"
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
    @Autowired ReplicaHealthMonitor replicaHealthMonitor;
    @Autowired RuntimeTelemetryPort telemetry;
    @Autowired TransactionRunner transactionRunner;

    private JdbcTemplate primaryJdbc;
    private JdbcTemplate replicaJdbc;

    @BeforeEach
    void setUp() {
        primaryJdbc = new JdbcTemplate(primaryDataSource);
        replicaJdbc = new JdbcTemplate(replicaDataSource);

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
        assertThat(replicaHealthMonitor.probeNow()).isTrue();
    }

    @Test
    void eventualReadsUseReplicaWhileStrongReadsWritesAndCacheReloadsUsePrimary() {
        // Seed marker product & completed order ONLY on REPLICA
        replicaJdbc.update("""
                INSERT INTO users(id, email, password_hash, full_name, role, status)
                VALUES (901, 'rep-user@example.test', 'hash', 'Replica User', 'CUSTOMER', 'ACTIVE')
                """);
        replicaJdbc.update("""
                INSERT INTO products(id, sku, name, description, price, stock_quantity, status, version)
                VALUES (501, 'REPLICA-ONLY-SKU', 'Replica Catalog Product', 'From replica', 150000.00, 12, 'ACTIVE', 0)
                """);
        replicaJdbc.update("""
                INSERT INTO orders(id, order_code, user_id, recipient_name, recipient_phone, shipping_address, status, total_amount, created_at, updated_at)
                VALUES (701, 'ORD-REPLICA-1', 901, 'Rep Buyer', '0900000000', 'Hanoi', 'COMPLETED', 450000.00, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """);
        replicaJdbc.update("""
                INSERT INTO order_items(id, order_id, product_id, product_name, unit_price, quantity, line_total)
                VALUES (801, 701, 501, 'Replica Catalog Product', 150000.00, 3, 450000.00)
                """);

        var beforeSnap = telemetry.snapshot();

        // 1. Eventual-consistency reads (Catalog search & Admin Dashboard summary) hit REPLICA
        var catalogPage = productQueryService.search("", 0, 10);
        assertThat(catalogPage.items()).extracting(Product::sku).containsExactly("REPLICA-ONLY-SKU");

        var summary = dashboardQueryService.getSummary();
        assertThat(summary.totalActiveProducts()).isEqualTo(1L);
        assertThat(summary.completedRevenue()).isEqualByComparingTo("450000.00");

        var afterReplicaReads = telemetry.snapshot();
        assertThat(afterReplicaReads.replicaSqlQueryCount()).isGreaterThan(beforeSnap.replicaSqlQueryCount());
        assertThat(afterReplicaReads.primarySqlQueryCount()).isEqualTo(beforeSnap.primarySqlQueryCount());

        // 2. Strong-consistency flows: Admin creates & updates product, Customer checks out and immediately views Order History
        users.save(new User(null, "admin-p@example.test", "hash", "Primary Admin", Role.ADMIN, UserStatus.ACTIVE, null));
        User buyer = users.save(new User(null, "buyer-p@example.test", "hash", "Primary Buyer", Role.CUSTOMER, UserStatus.ACTIVE, null));

        Product created = productService.create("admin-p@example.test", "PRIMARY-SKU-1", "Laptop V1", "Init", new BigDecimal("1000000.00"), 10);
        // Simulate stale old price on REPLICA for the same product ID
        replicaJdbc.update("""
                INSERT INTO products(id, sku, name, description, price, stock_quantity, status, version)
                VALUES (?, 'PRIMARY-SKU-1', 'Stale Replica Laptop', 'Stale', 500000.00, 99, 'ACTIVE', 0)
                """, created.id());

        // Admin updates price on PRIMARY (evicts cache after commit) -> next getById AND Admin searchStrong MUST load fresh PRIMARY price (1,200,000), NOT stale REPLICA (500,000)!
        productService.update("admin-p@example.test", created.id(), "Laptop V2 Fresh", "Updated", new BigDecimal("1200000.00"), 10);
        Product detailAfterUpdate = productQueryService.getById(created.id());
        assertThat(detailAfterUpdate.name()).isEqualTo("Laptop V2 Fresh");
        assertThat(detailAfterUpdate.price()).isEqualByComparingTo("1200000.00");

        var adminStrongList = productQueryService.searchStrong("PRIMARY-SKU-1", 0, 10);
        assertThat(adminStrongList.items()).extracting(Product::name).containsExactly("Laptop V2 Fresh");
        assertThat(adminStrongList.items().get(0).price()).isEqualByComparingTo("1200000.00");

        // Customer places order -> immediately opens Order History -> MUST see new order from PRIMARY despite Replica lag!
        cartService.put("buyer-p@example.test", created.id(), 2);
        Order order = cartService.checkout("buyer-p@example.test", "Primary Buyer", "0912345678", "144 Xuan Thuy");

        var myHistory = orderQueryService.findMine(buyer.id(), 0, 10);
        assertThat(myHistory.items()).extracting(Order::orderCode).containsExactly(order.orderCode());

        // 3. Reads inside an active write transaction — even when wrapped inside an outer EVENTUAL scope — NEVER switch to Replica (H07.9.3)
        productCache.clear();
        var insideNestedWriteTxPage = ReadWriteRoutingDataSource.withEventualConsistency(() ->
                transactionRunner.execute(() -> productQueryService.search("PRIMARY-SKU-1", 0, 10)));
        assertThat(insideNestedWriteTxPage.items()).extracting(Product::name).containsExactly("Laptop V2 Fresh");
    }

    @Test
    void replicaUnavailableFailsSafeEventualReadsToPrimaryWhileBadSqlGrammarPropagatesWithoutMasking() {
        users.save(new User(null, "admin-fs@example.test", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null));
        users.save(new User(null, "buyer-fs@example.test", "hash", "Buyer", Role.CUSTOMER, UserStatus.ACTIVE, null));
        Product p = productService.create("admin-fs@example.test", "FAILSAFE-01", "Resilient Mouse", "", new BigDecimal("300000.00"), 5);
        productCache.clear();

        // H03: When Replica is marked healthy, a bad SQL / missing-table grammar error MUST NOT be masked by silent fallback!
        replicaJdbc.execute("DROP TABLE products CASCADE");
        assertThatThrownBy(() -> productQueryService.search("", 0, 10))
                .isInstanceOf(org.springframework.dao.InvalidDataAccessResourceUsageException.class);
        assertThat(replicaHealthMonitor.isReplicaHealthy()).isTrue();

        // H02: Health probe runs `SELECT id FROM products LIMIT 1`, detects Replica schema unavailability, and marks replicaHealthy = false
        assertThat(replicaHealthMonitor.probeNow()).isFalse();
        assertThat(telemetry.snapshot().replicaHealthy()).isFalse();

        // Once marked unhealthy (or on connection failure), eventual-consistency catalog search fails safe to PRIMARY
        var page = productQueryService.search("", 0, 10);
        assertThat(page.items()).extracting(Product::sku).containsExactly("FAILSAFE-01");

        // Checkout & writes on PRIMARY continue operating without error
        cartService.put("buyer-fs@example.test", p.id(), 2);
        Order order = cartService.checkout("buyer-fs@example.test", "Buyer", "0909090909", "Hanoi");
        assertThat(order.totalAmount()).isEqualByComparingTo("600000.00");
        assertThat(primaryJdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, p.id()))
                .isEqualTo(3);
    }
}
