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
import java.util.concurrent.atomic.AtomicBoolean;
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
        productService = new ProductService(repository, noOpInventory, txRunner, adminUsers, cache,
                new ProductQueryService(repository, cache), (event, route, type, id, version, payload) -> "test-event");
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
    void concurrentReadersShouldShareValidLoader() throws Exception {
        Product created = productService.create("admin@example.com", "STAMPEDE-01", "Monitor 4K", "IPS", new BigDecimal("8500000"), 15);
        cache.clear();
        repository.resetReads();

        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);

        int threads = 40;
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        CountDownLatch allSubmitted = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Optional<Product>>> futures = new ArrayList<>(threads);

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    allSubmitted.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return cache.getOrLoad(created.id(), id -> {
                        loaderEntered.countDown();
                        try {
                            assertThat(releaseLoader.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return repository.findById(id);
                    });
                }));
            }
            assertThat(allSubmitted.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            assertThat(loaderEntered.await(5, TimeUnit.SECONDS)).isTrue();
            releaseLoader.countDown();

            for (Future<Optional<Product>> f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isPresent();
                assertThat(f.get(5, TimeUnit.SECONDS).orElseThrow().sku()).isEqualTo("STAMPEDE-01");
            }
            assertThat(repository.findByIdCount.get()).isEqualTo(1);
            assertThat(cache.inFlightCount()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void invalidationDuringCacheLoadMustNotPublishStaleEntry() throws Exception {
        Product v1 = productService.create("admin@example.com", "RACE-H04-1", "Phone V1", "Old", new BigDecimal("10000000"), 10);
        cache.clear();

        CountDownLatch staleSnapshotRead = new CountDownLatch(1);
        CountDownLatch allowLoaderPublishAttempt = new CountDownLatch(1);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<Optional<Product>> staleReader = pool.submit(() -> cache.getOrLoad(v1.id(), id -> {
                Optional<Product> snapshot = repository.findById(id); // reads Phone V1 (stock=10)
                staleSnapshotRead.countDown();
                try {
                    assertThat(allowLoaderPublishAttempt.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return snapshot;
            }));

            assertThat(staleSnapshotRead.await(5, TimeUnit.SECONDS)).isTrue();

            // Concurrent writer commits V2 and invalidates cache BEFORE Thread A attempts publication
            Product v2 = new Product(v1.id(), v1.sku(), "Phone V2", "New", new BigDecimal("12000000"), 6, ProductStatus.ACTIVE, 1L);
            repository.save(v2);
            cache.evict(v1.id());

            // Let Thread A finish and attempt atomic check-and-publish
            allowLoaderPublishAttempt.countDown();
            assertThat(staleReader.get(5, TimeUnit.SECONDS)).isPresent();

            // Stale V1 MUST NOT have been published into the cache after invalidation!
            assertThat(cache.get(v1.id())).isEmpty();
            Product nextRead = productService.getById(v1.id());
            assertThat(nextRead.name()).isEqualTo("Phone V2");
            assertThat(nextRead.stockQuantity()).isEqualTo(6);
            assertThat(cache.inFlightCount()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void newRequestAfterInvalidationMustRespectNewGeneration() throws Exception {
        Product v1 = productService.create("admin@example.com", "GEN-H04-2", "Tablet V1", "Old", new BigDecimal("7000000"), 8);
        cache.clear();

        CountDownLatch gen1LoaderPaused = new CountDownLatch(1);
        CountDownLatch releaseGen1Loader = new CountDownLatch(1);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            // Loader 1 (generation 1) starts and pauses mid-flight holding V1
            Future<Optional<Product>> oldGenCall = pool.submit(() -> cache.getOrLoad(v1.id(), id -> {
                Optional<Product> oldVal = repository.findById(id);
                gen1LoaderPaused.countDown();
                try {
                    assertThat(releaseGen1Loader.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return oldVal;
            }));

            assertThat(gen1LoaderPaused.await(5, TimeUnit.SECONDS)).isTrue();

            // Writer updates DB to V2 and invalidates key while Loader 1 is STILL running
            Product v2 = new Product(v1.id(), v1.sku(), "Tablet V2 Fresh", "New", new BigDecimal("7500000"), 3, ProductStatus.ACTIVE, 1L);
            repository.save(v2);
            cache.evict(v1.id());

            // New request arriving AFTER invalidation MUST NOT join old generation's future — it must load V2 immediately!
            Product postInvalidationRead = productService.getById(v1.id());
            assertThat(postInvalidationRead.name()).isEqualTo("Tablet V2 Fresh");
            assertThat(postInvalidationRead.stockQuantity()).isEqualTo(3);

            // Now release old Loader 1 -> must neither overwrite V2 in cache nor leave dangling in-flight state
            releaseGen1Loader.countDown();
            oldGenCall.get(5, TimeUnit.SECONDS);

            assertThat(cache.get(v1.id())).isPresent();
            assertThat(cache.get(v1.id()).orElseThrow().name()).isEqualTo("Tablet V2 Fresh");
            assertThat(cache.get(v1.id()).orElseThrow().stockQuantity()).isEqualTo(3);
            assertThat(cache.inFlightCount()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void loaderExceptionMustReleaseInFlightEntry() {
        Product created = productService.create("admin@example.com", "ERR-H04-3", "Router WiFi 7", "AX", new BigDecimal("3200000"), 5);
        cache.clear();

        AtomicBoolean failOnce = new AtomicBoolean(true);
        assertThatThrownBy(() -> cache.getOrLoad(created.id(), id -> {
            if (failOnce.compareAndSet(true, false)) {
                throw new IllegalStateException("Transient DB socket error");
            }
            return repository.findById(id);
        })).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Transient DB socket error");

        // In-flight entry MUST be cleaned up after exception so subsequent callers succeed
        assertThat(cache.inFlightCount()).isZero();
        Product recovered = productService.getById(created.id());
        assertThat(recovered.sku()).isEqualTo("ERR-H04-3");
        assertThat(cache.inFlightCount()).isZero();
    }

    @Test
    void cacheInvalidationMustNotWaitForJdbcLoader() throws Exception {
        Product created = productService.create("admin@example.com", "NOWAIT-H04-4", "Webcam 4K", "USB-C", new BigDecimal("1900000"), 11);
        cache.clear();

        CountDownLatch jdbcBlocked = new CountDownLatch(1);
        CountDownLatch releaseJdbc = new CountDownLatch(1);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<ProductPage> blockedPageLoader = pool.submit(() -> cache.getOrLoadPage("", 0, 20, () -> {
                jdbcBlocked.countDown();
                try {
                    releaseJdbc.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return repository.searchActive("", 0, 20);
            }));

            assertThat(jdbcBlocked.await(5, TimeUnit.SECONDS)).isTrue();

            // Eviction & clear on a transaction thread MUST complete immediately without waiting for blocked JDBC loader
            Future<?> evictionCall = pool.submit(() -> {
                cache.evict(created.id());
                cache.clear();
            });
            evictionCall.get(500, TimeUnit.MILLISECONDS);

            releaseJdbc.countDown();
            blockedPageLoader.get(5, TimeUnit.SECONDS);
            assertThat(cache.inFlightCount()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void adminUpdateStockAndSoftDeleteInvalidateItemAndPageCachesAfterCommit() {
        Product created = productService.create("admin@example.com", "INV-CACHE-1", "Mouse Wireless", "2.4G", new BigDecimal("350000"), 12);

        assertThat(productService.getById(created.id()).stockQuantity()).isEqualTo(12);
        assertThat(productService.search("", 0, 20).items()).hasSize(1);

        productService.update("admin@example.com", created.id(), "Mouse Wireless V2", "BT+2.4G", new BigDecimal("420000"), 7);

        Product afterUpdate = productService.getById(created.id());
        assertThat(afterUpdate.name()).isEqualTo("Mouse Wireless V2");
        assertThat(afterUpdate.price()).isEqualByComparingTo("420000");
        assertThat(afterUpdate.stockQuantity()).isEqualTo(7);

        productService.delete(created.id());
        assertThatThrownBy(() -> productService.getById(created.id()))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThat(productService.search("", 0, 20).items()).isEmpty();
    }

    @Test
    void rollbackMustNotExposeUncommittedProduct() {
        Product created = productService.create("admin@example.com", "ROLLBACK-1", "Keyboard", "Mech", new BigDecimal("900000"), 10);
        assertThat(productService.getById(created.id()).stockQuantity()).isEqualTo(10);

        assertThatThrownBy(() -> txRunner.execute(() -> {
            Product uncommitted = new Product(created.id(), created.sku(), "Uncommitted Dirty Name", "Dirty",
                    new BigDecimal("1"), 999, ProductStatus.ACTIVE, 2L);
            // Register post-commit put, then simulate DB rollback (afterCommit is NOT invoked!)
            cache.put(uncommitted);
            throw new IllegalStateException("Simulated DB rollback");
        })).isInstanceOf(IllegalStateException.class);

        // Next read MUST NOT see "Uncommitted Dirty Name" (999); reloads committed value (10) cleanly
        Product afterRollback = productService.getById(created.id());
        assertThat(afterRollback.name()).isEqualTo("Keyboard");
        assertThat(afterRollback.stockQuantity()).isEqualTo(10);
    }

    @Test
    void cacheAndDatabasePoolMustNotDeadlockUnderMixedLoad() throws Exception {
        Product created = productService.create("admin@example.com", "POOL-LOCK-1", "SSD NVMe", "Gen4", new BigDecimal("2000000"), 50);
        cache.clear();

        // Bounded 2-connection pool shared between writers (holding connection while calling cache.evict)
        // and concurrent item/page cache loaders waiting for a connection
        Semaphore tinyConnectionPool = new Semaphore(2);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (int w = 0; w < 12; w++) {
                final int step = w;
                tasks.add(pool.submit(() -> {
                    for (int iter = 0; iter < 10; iter++) {
                        if (!tinyConnectionPool.tryAcquire(3, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Deadlock acquiring DB connection for writer");
                        }
                        try {
                            Product next = new Product(created.id(), created.sku(), created.name(), created.description(),
                                    new BigDecimal(2_000_000 + step * 1_000L), 50 - (iter % 10), ProductStatus.ACTIVE, (long) iter);
                            repository.save(next);
                            cache.evict(created.id());
                        } finally {
                            tinyConnectionPool.release();
                        }
                    }
                    return null;
                }));
            }
            for (int r = 0; r < 24; r++) {
                final int readerIdx = r;
                tasks.add(pool.submit(() -> {
                    for (int iter = 0; iter < 15; iter++) {
                        if (readerIdx % 2 == 0) {
                            cache.getOrLoadPage("", iter % 3, 20, () -> {
                                try {
                                    if (!tinyConnectionPool.tryAcquire(3, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("Deadlock acquiring DB connection for page loader");
                                    }
                                    try {
                                        return repository.searchActive("", 0, 20);
                                    } finally {
                                        tinyConnectionPool.release();
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new RuntimeException(e);
                                }
                            });
                        } else {
                            cache.getOrLoad(created.id(), id -> {
                                try {
                                    if (!tinyConnectionPool.tryAcquire(3, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("Deadlock acquiring DB connection for item loader");
                                    }
                                    try {
                                        return repository.findById(id);
                                    } finally {
                                        tinyConnectionPool.release();
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new RuntimeException(e);
                                }
                            });
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : tasks) {
                f.get(10, TimeUnit.SECONDS);
            }
            assertThat(cache.inFlightCount()).isZero();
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

        void resetReads() {
            findByIdCount.set(0);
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
