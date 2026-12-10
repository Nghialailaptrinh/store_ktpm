package vn.edu.sales.application.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.edu.sales.application.port.out.*;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.*;
import vn.edu.sales.infrastructure.cache.InMemoryProductCache;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductCacheTest {

    private CountingProductRepository repository;
    private InMemoryProductCache cache;
    private ProductService productService;
    private TransactionRunner txRunner;

    @BeforeEach
    void setUp() {
        repository = new CountingProductRepository();
        cache = new InMemoryProductCache(true, 1000, Duration.ofSeconds(60), 100, Duration.ofSeconds(30));
        txRunner = new SimulatedSpringTxRunner();
        UserRepository adminUsers = new UserRepository() {
            @Override
            public User save(User user) { return user; }
            @Override
            public Optional<User> findById(Long id) {
                return Optional.of(new User(id, "admin@example.com", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null));
            }
            @Override
            public Optional<User> findByEmail(String email) {
                return Optional.of(new User(1L, email, "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null));
            }
            @Override
            public boolean existsByEmail(String email) { return true; }
            @Override
            public long count() { return 1; }
            @Override
            public void updatePassword(Long id, String passwordHash) {}
        };
        InventoryStore noOpInventory = new InventoryStore() {
            @Override
            public void record(Long productId, Long orderId, String type, int quantityChange,
                               int stockBefore, int stockAfter, String referenceCode, String note, Long actorUserId) {}
            @Override
            public List<Movement> byProduct(Long productId) { return List.of(); }
        };
        productService = new ProductService(repository, noOpInventory, txRunner, adminUsers, cache);
    }

    @Test
    void coldMissThenWarmHitAvoidsRepeatedRepositoryQueriesAndRecordsMetrics() {
        Product created = productService.create("admin@example.com", "CACHE-01", "Laptop Pro", "Fast", new BigDecimal("25000000"), 10);
        repository.resetReads();

        Product firstRead = productService.getById(created.id());
        Product secondRead = productService.getById(created.id());
        Product thirdRead = productService.getById(created.id());

        assertThat(firstRead.name()).isEqualTo("Laptop Pro");
        assertThat(secondRead.name()).isEqualTo("Laptop Pro");
        assertThat(thirdRead.name()).isEqualTo("Laptop Pro");
        assertThat(repository.findByIdCount.get()).isEqualTo(1);
        assertThat(cache.stats().hitCount()).isGreaterThanOrEqualTo(2);
        assertThat(cache.stats().hitRate()).isGreaterThan(0.5);
    }

    @Test
    void concurrentColdReadsTriggerSingleFlightDatabaseQueryAvoidingCacheStampede() throws Exception {
        Product created = productService.create("admin@example.com", "STAMPEDE-01", "Monitor 4K", "IPS", new BigDecimal("8500000"), 15);
        cache.clear();
        repository.resetReads();
        repository.readDelayMs = 25;

        int threads = 40;
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Product>> futures = new ArrayList<>(threads);

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return productService.getById(created.id());
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (Future<Product> f : futures) {
                assertThat(f.get(10, TimeUnit.SECONDS).sku()).isEqualTo("STAMPEDE-01");
            }
            assertThat(repository.findByIdCount.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void adminUpdateStockAndSoftDeleteInvalidateItemAndPageCachesAfterCommit() {
        Product created = productService.create("admin@example.com", "INV-CACHE-1", "Mouse Wireless", "2.4G", new BigDecimal("350000"), 12);

        // Warm up both detail and page caches
        assertThat(productService.getById(created.id()).stockQuantity()).isEqualTo(12);
        assertThat(productService.search("", 0, 20).items()).hasSize(1);

        // Admin updates price and stock
        productService.update("admin@example.com", created.id(), "Mouse Wireless V2", "BT+2.4G", new BigDecimal("420000"), 7);

        Product afterUpdate = productService.getById(created.id());
        assertThat(afterUpdate.name()).isEqualTo("Mouse Wireless V2");
        assertThat(afterUpdate.price()).isEqualByComparingTo("420000");
        assertThat(afterUpdate.stockQuantity()).isEqualTo(7);

        // Admin soft-deletes product -> immediately evicted and 404 on getById
        productService.delete(created.id());
        assertThatThrownBy(() -> productService.getById(created.id()))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThat(productService.search("", 0, 20).items()).isEmpty();
    }

    @Test
    void rolledBackTransactionDoesNotLeaveUncommittedValueInCache() {
        Product created = productService.create("admin@example.com", "ROLLBACK-1", "Keyboard", "Mech", new BigDecimal("900000"), 10);
        assertThat(productService.getById(created.id()).stockQuantity()).isEqualTo(10);

        assertThatThrownBy(() -> txRunner.execute(() -> {
            cache.evict(created.id());
            throw new IllegalStateException("Simulated DB rollback");
        })).isInstanceOf(IllegalStateException.class);

        // Next read reloads committed value (10) cleanly from repository
        assertThat(productService.getById(created.id()).stockQuantity()).isEqualTo(10);
    }

    @Test
    void concurrentReadsAndAdminWritesNeverExposeStaleFinalPrice() throws Exception {
        Product created = productService.create("admin@example.com", "CONC-RW-1", "Headset", "ANC", new BigDecimal("1000000"), 20);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<?>> readers = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                readers.add(pool.submit(() -> {
                    for (int k = 0; k < 25; k++) {
                        Product p = productService.getById(created.id());
                        assertThat(p.sku()).isEqualTo("CONC-RW-1");
                    }
                }));
            }
            for (int step = 1; step <= 10; step++) {
                productService.update("admin@example.com", created.id(), "Headset", "ANC",
                        new BigDecimal(1_000_000 + step * 50_000), 20 - step);
            }
            for (Future<?> f : readers) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        Product finalProduct = productService.getById(created.id());
        assertThat(finalProduct.price()).isEqualByComparingTo("1500000");
        assertThat(finalProduct.stockQuantity()).isEqualTo(10);
    }

    @Test
    void pageLoaderWaitingOnExhaustedConnectionPoolNeverDeadlocksWithTransactionEvictAndRefusesStaleWrite() throws Exception {
        Product created = productService.create("admin@example.com", "POOL-LOCK-1", "SSD NVMe", "Gen4", new BigDecimal("2000000"), 10);
        cache.clear();

        // Simulate a 1-connection pool already held by a write transaction while a page cache loader blocks waiting for it
        Semaphore singleDbConnection = new Semaphore(1);
        singleDbConnection.acquire();

        CountDownLatch loaderEntered = new CountDownLatch(1);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<ProductPage> reader = pool.submit(() -> cache.getOrLoadPage("", 0, 20, () -> {
                loaderEntered.countDown();
                try {
                    if (!singleDbConnection.tryAcquire(3, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Deadlock: cache eviction blocked connection release");
                    }
                    try {
                        // Return pre-update snapshot (stock=10) loaded right as connection rotated
                        return new ProductPage(List.of(created), 0, 20, 1, 1);
                    } finally {
                        singleDbConnection.release();
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ex);
                }
            }));

            assertThat(loaderEntered.await(2, TimeUnit.SECONDS)).isTrue();

            // Write transaction updates stock to 4 and calls cache.evict() -> productPages.invalidateAll() BEFORE releasing DB connection
            Product updated = new Product(created.id(), created.sku(), created.name(), created.description(),
                    created.price(), 4, ProductStatus.ACTIVE, 1L);
            repository.save(updated);
            cache.evict(created.id());
            singleDbConnection.release();

            ProductPage readerResult = reader.get(3, TimeUnit.SECONDS);
            assertThat(readerResult.items()).hasSize(1);

            // Generation fence ensures the pre-eviction loader did NOT poison the page cache with stale stock=10
            ProductPage freshPage = productService.search("", 0, 20);
            assertThat(freshPage.items().get(0).stockQuantity()).isEqualTo(4);
        } finally {
            pool.shutdownNow();
        }
    }

    private static class SimulatedSpringTxRunner implements TransactionRunner {
        @Override
        public <T> T execute(Supplier<T> work) {
            boolean started = false;
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.initSynchronization();
                started = true;
            }
            try {
                T result = work.get();
                if (started) {
                    for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                        sync.afterCommit();
                    }
                }
                return result;
            } finally {
                if (started) {
                    TransactionSynchronizationManager.clearSynchronization();
                }
            }
        }
    }

    private static class CountingProductRepository implements ProductRepository {
        private final List<Product> store = new ArrayList<>();
        private long nextId = 1L;
        final AtomicInteger findByIdCount = new AtomicInteger();
        volatile long readDelayMs = 0L;

        void resetReads() {
            findByIdCount.set(0);
            readDelayMs = 0L;
        }

        @Override
        public synchronized Product save(Product p) {
            Long id = p.id() == null ? nextId++ : p.id();
            long version = p.version() == null ? 0L : p.version() + 1;
            Product saved = new Product(id, p.sku(), p.name(), p.description(), p.price(), p.stockQuantity(), p.status(), version);
            store.removeIf(item -> item.id().equals(id));
            store.add(saved);
            return saved;
        }

        @Override
        public synchronized List<Product> findAllActive() {
            return store.stream().filter(p -> p.status() == ProductStatus.ACTIVE).toList();
        }

        @Override
        public synchronized ProductPage searchActive(String query, int page, int size) {
            List<Product> active = findAllActive();
            return new ProductPage(active, page, size, active.size(), active.isEmpty() ? 0 : 1);
        }

        @Override
        public Optional<Product> findById(Long id) {
            findByIdCount.incrementAndGet();
            if (readDelayMs > 0) {
                try {
                    Thread.sleep(readDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            synchronized (this) {
                return store.stream().filter(p -> p.id().equals(id)).findFirst();
            }
        }

        @Override
        public synchronized List<Product> findAllByIdsForUpdate(List<Long> ids) {
            return store.stream().filter(p -> ids.contains(p.id())).toList();
        }

        @Override
        public synchronized List<Product> saveAll(List<Product> products) {
            return products.stream().map(this::save).toList();
        }

        @Override
        public synchronized boolean existsBySku(String sku) {
            return store.stream().anyMatch(p -> p.sku().equalsIgnoreCase(sku));
        }
    }
}
