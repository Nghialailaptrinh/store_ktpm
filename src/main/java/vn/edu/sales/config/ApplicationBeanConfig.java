package vn.edu.sales.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.sales.application.port.out.*;
import vn.edu.sales.application.service.*;

@Configuration
public class ApplicationBeanConfig {
    @Bean
    CurrentUserService currentUserService(UserRepository users) {
        return new CurrentUserService(users);
    }

    @Bean
    CartService cartService(CartStore carts, UserRepository users, ProductRepository products,
                            OrderService orders, TransactionRunner transactions, CustomerCommandLock locks) {
        return new CartService(carts, users, products, orders, transactions, locks);
    }

    @Bean
    ProductQueryService productQueryService(ProductRepository products, ProductReadCache productCache) {
        return new ProductQueryService(products, productCache);
    }

    @Bean
    ProductService productService(ProductRepository products, InventoryStore inventory,
                                  TransactionRunner transactions, UserRepository users,
                                  ProductReadCache productCache, ProductQueryService productQueryService,
                                  DomainEventOutboxPort outbox) {
        return new ProductService(products, inventory, transactions, users, productCache, productQueryService, outbox);
    }

    @Bean
    OrderService orderService(OrderRepository orderRepository, ProductRepository productRepository,
                              UserRepository userRepository, TransactionRunner transactionRunner,
                              InventoryStore inventoryStore,
                              OrderQueryService orderQueryService, ProductReadCache productCache,
                              DomainEventOutboxPort outbox, FulfillmentIntegrationStore fulfillment) {
        return new OrderService(orderRepository, productRepository, userRepository,
                transactionRunner, inventoryStore, orderQueryService, productCache, outbox, fulfillment);
    }

    @Bean
    OrderQueryService orderQueryService(OrderReadStore orderReadStore) {
        return new OrderQueryService(orderReadStore);
    }

    @Bean
    AdminDashboardQueryService adminDashboardQueryService(
            AdminDashboardReadStore readStore,
            SalesProjectionPort salesProjectionPort
    ) {
        return new AdminDashboardQueryService(readStore, salesProjectionPort);
    }

    @Bean
    AuthService authService(UserRepository users, PasswordHasher passwords, TokenProvider tokens) {
        return new AuthService(users, passwords, tokens);
    }

    @Bean
    InventoryService inventoryService(InventoryStore inventory, ProductRepository products,
                                      UserRepository users, TransactionRunner transactions,
                                      ProductReadCache productCache, DomainEventOutboxPort outbox, InventoryHistory history) {
        return new InventoryService(inventory, products, users, transactions, productCache, outbox, history);
    }

    @Bean
    AdminMessagingService adminMessagingService(MessagingOperationsPort messaging) {
        return new AdminMessagingService(messaging);
    }

    @Bean
    NotificationService notificationService(NotificationStore notifications, UserRepository users,
                                            TransactionRunner transactions) {
        return new NotificationService(notifications, users, transactions);
    }

    @Bean
    PasswordChangeService passwordChangeService(UserRepository users, PasswordHasher passwords,
                                                TransactionRunner transactions) {
        return new PasswordChangeService(users, passwords, transactions);
    }

    @Bean
    OrderCommandService orderCommandService(OrderService orders, CartService carts,
                                           IdempotencyStore idempotency, CustomerCommandLock locks,
                                           TransactionRunner transactions, UserRepository users) {
        return new OrderCommandService(orders, carts, idempotency, locks, transactions, users);
    }
}
