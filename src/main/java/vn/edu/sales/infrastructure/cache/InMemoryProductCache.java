package vn.edu.sales.infrastructure.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;

import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * High-concurrency bounded in-memory Cache-Aside adapter with monotonic TTL,
 * per-key single-flight stampede protection, LRU-approximate eviction, and
 * Spring post-commit invalidation.
 */
public class InMemoryProductCache implements ProductReadCache {
    private static final Logger log = LoggerFactory.getLogger(InMemoryProductCache.class);

    private final BoundedTtlSegment<Long, Product> productById;
    private final BoundedTtlSegment<String, ProductPage> productPages;
    private final boolean enabled;

    public InMemoryProductCache() {
        this(true, 5_000, Duration.ofSeconds(60), 500, Duration.ofSeconds(30));
    }

    public InMemoryProductCache(boolean enabled, long maxItems, Duration itemTtl,
                                long maxPages, Duration pageTtl) {
        this.enabled = enabled;
        this.productById = new BoundedTtlSegment<>((int) Math.max(16, maxItems), itemTtl.toNanos());
        this.productPages = new BoundedTtlSegment<>((int) Math.max(16, maxPages), pageTtl.toNanos());
    }

    @Override
    public Optional<Product> get(Long productId) {
        if (!enabled || productId == null) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(productById.getIfPresent(productId));
        } catch (RuntimeException ex) {
            log.warn("Product cache get failed for id={}, falling back to DB", productId, ex);
            return Optional.empty();
        }
    }

    @Override
    public Optional<Product> getOrLoad(Long productId, Function<Long, Optional<Product>> loader) {
        if (!enabled || productId == null) {
            return loader.apply(productId);
        }
        try {
            Product cached = productById.getOrCompute(productId, id -> loader.apply(id)
                    .filter(p -> p.status() == ProductStatus.ACTIVE)
                    .orElse(null));
            return Optional.ofNullable(cached);
        } catch (RuntimeException ex) {
            log.warn("Product cache getOrLoad failed for id={}, falling back to DB", productId, ex);
            return loader.apply(productId);
        }
    }

    @Override
    public ProductPage getOrLoadPage(String query, int page, int size, Supplier<ProductPage> loader) {
        String normalized = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (!enabled || page > 9) {
            return loader.get();
        }
        String key = normalized + "|" + page + "|" + size;
        try {
            return productPages.getOrCompute(key, k -> loader.get());
        } catch (RuntimeException ex) {
            log.warn("Product page cache failed for key={}, falling back to DB", key, ex);
            return loader.get();
        }
    }

    @Override
    public void put(Product product) {
        if (!enabled || product == null || product.id() == null) {
            return;
        }
        Runnable postCommit = () -> {
            if (product.status() == ProductStatus.ACTIVE) {
                productById.put(product.id(), product);
            } else {
                productById.invalidate(product.id());
            }
            productPages.invalidateAll();
        };
        runNowAndAfterCommit(postCommit, () -> {
            productById.invalidate(product.id());
            productPages.invalidateAll();
        });
    }

    @Override
    public void evict(Long productId) {
        if (productId == null) {
            clear();
            return;
        }
        Runnable invalidate = () -> {
            productById.invalidate(productId);
            productPages.invalidateAll();
        };
        runNowAndAfterCommit(invalidate, invalidate);
    }

    @Override
    public void evictAll(Collection<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return;
        }
        List<Long> copy = List.copyOf(productIds);
        Runnable invalidate = () -> {
            productById.invalidateAll(copy);
            productPages.invalidateAll();
        };
        runNowAndAfterCommit(invalidate, invalidate);
    }

    @Override
    public void clear() {
        Runnable invalidateAll = () -> {
            productById.invalidateAll();
            productPages.invalidateAll();
        };
        runNowAndAfterCommit(invalidateAll, invalidateAll);
    }

    @Override
    public CacheStats stats() {
        long hits = productById.hitCount.sum() + productPages.hitCount.sum();
        long misses = productById.missCount.sum() + productPages.missCount.sum();
        long evictions = productById.evictionCount.sum() + productPages.evictionCount.sum();
        long size = productById.estimatedSize() + productPages.estimatedSize();
        long total = hits + misses;
        double hitRate = total == 0 ? 0.0 : (double) hits / total;
        return new CacheStats(hits, misses, evictions, size, hitRate);
    }

    private void runNowAndAfterCommit(Runnable postCommitAction, Runnable immediateInvalidation) {
        try {
            immediateInvalidation.run();
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            postCommitAction.run();
                        } catch (RuntimeException ex) {
                            log.warn("Post-commit cache invalidation failed", ex);
                        }
                    }
                });
            } else {
                postCommitAction.run();
            }
        } catch (RuntimeException ex) {
            log.warn("Cache invalidation failed", ex);
        }
    }

    private static final class BoundedTtlSegment<K, V> {
        private final ConcurrentHashMap<K, Entry<V>> map = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<K, CompletableFuture<V>> inFlight = new ConcurrentHashMap<>();
        private final AtomicLong generation = new AtomicLong();
        private final int maxSize;
        private final long ttlNanos;
        private final LongAdder hitCount = new LongAdder();
        private final LongAdder missCount = new LongAdder();
        private final LongAdder evictionCount = new LongAdder();
        private final AtomicBoolean evicting = new AtomicBoolean(false);

        BoundedTtlSegment(int maxSize, long ttlNanos) {
            this.maxSize = maxSize;
            this.ttlNanos = ttlNanos;
        }

        V getIfPresent(K key) {
            long now = System.nanoTime();
            Entry<V> entry = map.get(key);
            if (entry == null) {
                missCount.increment();
                return null;
            }
            if (now - entry.writtenAtNanos > ttlNanos) {
                if (map.remove(key, entry)) {
                    evictionCount.increment();
                }
                missCount.increment();
                return null;
            }
            entry.lastAccessNanos = now;
            hitCount.increment();
            return entry.value;
        }

        V getOrCompute(K key, Function<K, V> loader) {
            long now = System.nanoTime();
            Entry<V> fast = map.get(key);
            if (fast != null && (now - fast.writtenAtNanos) <= ttlNanos) {
                fast.lastAccessNanos = now;
                hitCount.increment();
                return fast.value;
            }

            // Non-blocking single-flight: never hold a ConcurrentHashMap bucket monitor across JDBC I/O,
            // otherwise map.clear()/remove() inside an active DB transaction can deadlock with a loader
            // waiting for a HikariCP connection from an exhausted pool.
            CompletableFuture<V> created = new CompletableFuture<>();
            CompletableFuture<V> existingFlight = inFlight.putIfAbsent(key, created);
            if (existingFlight != null) {
                try {
                    V shared = existingFlight.join();
                    if (shared != null) {
                        hitCount.increment();
                    } else {
                        missCount.increment();
                    }
                    return shared;
                } catch (CompletionException ex) {
                    if (ex.getCause() instanceof RuntimeException runtimeEx) {
                        throw runtimeEx;
                    }
                    throw ex;
                }
            }

            long genBeforeLoad = generation.get();
            try {
                long checkTime = System.nanoTime();
                Entry<V> recheck = map.get(key);
                if (recheck != null && (checkTime - recheck.writtenAtNanos) <= ttlNanos) {
                    recheck.lastAccessNanos = checkTime;
                    hitCount.increment();
                    created.complete(recheck.value);
                    return recheck.value;
                }

                V value = loader.apply(key);
                missCount.increment();
                if (value != null && generation.get() == genBeforeLoad) {
                    long writeTime = System.nanoTime();
                    map.put(key, new Entry<>(value, writeTime, writeTime));
                    evictIfOverCapacity();
                }
                created.complete(value);
                return value;
            } catch (RuntimeException | Error ex) {
                created.completeExceptionally(ex);
                throw ex;
            } finally {
                inFlight.remove(key, created);
            }
        }

        void put(K key, V value) {
            generation.incrementAndGet();
            if (value == null) {
                map.remove(key);
                return;
            }
            long now = System.nanoTime();
            map.put(key, new Entry<>(value, now, now));
            evictIfOverCapacity();
        }

        void invalidate(K key) {
            generation.incrementAndGet();
            map.remove(key);
        }

        void invalidateAll(Collection<K> keys) {
            generation.incrementAndGet();
            for (K key : keys) {
                map.remove(key);
            }
        }

        void invalidateAll() {
            generation.incrementAndGet();
            map.clear();
        }

        long estimatedSize() {
            return map.size();
        }

        private void evictIfOverCapacity() {
            if (map.size() <= maxSize || !evicting.compareAndSet(false, true)) {
                return;
            }
            try {
                long now = System.nanoTime();
                for (Map.Entry<K, Entry<V>> item : map.entrySet()) {
                    if (now - item.getValue().writtenAtNanos > ttlNanos) {
                        if (map.remove(item.getKey(), item.getValue())) {
                            evictionCount.increment();
                        }
                    }
                }
                int excess = map.size() - maxSize;
                if (excess > 0) {
                    int toEvict = Math.max(excess, Math.max(1, maxSize / 10));
                    map.entrySet().stream()
                            .sorted(Comparator.comparingLong(e -> e.getValue().lastAccessNanos))
                            .limit(toEvict)
                            .forEach(e -> {
                                if (map.remove(e.getKey(), e.getValue())) {
                                    evictionCount.increment();
                                }
                            });
                }
            } finally {
                evicting.set(false);
            }
        }

        private static final class Entry<V> {
            final V value;
            final long writtenAtNanos;
            volatile long lastAccessNanos;

            Entry(V value, long writtenAtNanos, long lastAccessNanos) {
                this.value = value;
                this.writtenAtNanos = writtenAtNanos;
                this.lastAccessNanos = lastAccessNanos;
            }
        }
    }
}
