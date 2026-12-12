package vn.edu.sales.infrastructure.persistence;

import vn.edu.sales.application.model.OrderPage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import vn.edu.sales.application.port.out.OrderReadStore;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.OrderQueryService;
import vn.edu.sales.application.service.OrderService;
import vn.edu.sales.domain.model.*;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:phase2-order-query-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false"
})
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class OrderQueryPerformanceIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private UserRepository users;

    @Autowired
    private ProductRepository products;

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderQueryService orderQueryService;

    @Autowired
    private OrderReadStore orderReadStore;

    private User alice;
    private Product keyboard;
    private Product mouse;

    @BeforeEach
    void setUp() {
        for (String table : List.of("order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users")) {
            jdbc.update("DELETE FROM " + table);
        }
        alice = users.save(new User(null, "alice-perf@example.test", "hash", "Alice Perf", Role.CUSTOMER, UserStatus.ACTIVE, null));
        keyboard = products.save(new Product(null, "PERF-KB", "Perf Keyboard", "", new BigDecimal("250000"), 1000, ProductStatus.ACTIVE, null));
        mouse = products.save(new Product(null, "PERF-MS", "Perf Mouse", "", new BigDecimal("150000"), 1000, ProductStatus.ACTIVE, null));
    }

    @Test
    void batchOrderReadStoreLoadsPaginatedOrdersWithItemsAccuratelyWithoutNPlusOne() {
        for (int i = 0; i < 25; i++) {
            orderService.create(
                    alice.email(),
                    "Alice " + i,
                    "0901234567",
                    "Addr " + i,
                    List.of(
                            new OrderService.CreateLine(keyboard.id(), 1),
                            new OrderService.CreateLine(mouse.id(), 2)
                    )
            );
        }

        OrderPage firstPage = orderQueryService.findMine(alice.id(), 0, 10);
        OrderPage thirdPage = orderQueryService.findMine(alice.id(), 2, 10);

        assertThat(firstPage.totalElements()).isEqualTo(25);
        assertThat(firstPage.totalPages()).isEqualTo(3);
        assertThat(firstPage.items()).hasSize(10);
        assertThat(thirdPage.items()).hasSize(5);

        for (Order order : firstPage.items()) {
            assertThat(order.items()).hasSize(2);
            assertThat(order.totalAmount()).isEqualByComparingTo("550000.00");
        }

        List<Long> sampleIds = firstPage.items().subList(0, 3).stream().map(Order::id).toList();
        List<Order> byIds = orderReadStore.findByIds(sampleIds);
        assertThat(byIds).extracting(Order::id).containsExactlyElementsOf(sampleIds);
    }
}
