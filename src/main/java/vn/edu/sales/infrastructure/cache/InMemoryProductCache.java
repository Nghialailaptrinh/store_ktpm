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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Bounded in-memory Cache-Aside adapter with monotonic TTL, lock-free JDBC single-flight
 * stampede protection, atomic generation-fenced publication, and Spring post-commit invalidation (H04).
 *
 * Consistency contract (H04.6.5):
 * - Single-item segment (`productById`, default TTL 60s) is loaded exclusively from PRIMARY (`STRONG`).
 * - Public catalog page segment (`productPages`, pages 0..9, default TTL 30s) is `EVENTUAL` (may load from
 *   healthy Read Replica within lag policy); Admin management queries (`searchStrong`) bypass this cache.
 * - Order creation, cart checkout, pricing, and stock deduction NEVER consult this cache.
 */
public class InMemoryProductCache implements ProductReadCache {
    private static final Logger log = LoggerFactory.getLogger(InMemoryProductCache.class);
    private static final Duration DEFAULT_FLIGHT_WAIT_TIMEOUT = Duration.ofSeconds(12);

    private final BoundedTtlSegment<Long, Product> productById;
    private final BoundedTtlSegment<String, ProductPage> productPages;
    private final boolean enabled;

    public InMemoryProductCache() {
        this(true, 5_000, Duration.ofSeconds(60), 500, Duration.ofSeconds(30), DEFAULT_FLIGHT_WAIT_TIMEOUT);
    }

    public InMemoryProductCache(boolean enabled, long maxItems, Duration itemTtl,
                                long maxPages, Duration pageTtl) {
        this(enabled, maxItems, itemTtl, maxPages, pageTtl, DEFAULT_FLIGHT_WAIT_TIMEOUT);
    }

    public InMemoryProductCache(boolean enabled, long maxItems, Duration itemTtl,
                                long maxPages, Duration pageTtl, Duration flightWaitTimeout) {
        this.enabled = enabled;
        long waitNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(50), flightWaitTimeout.toNanos());
        this.productById = new BoundedTtlSegment<>((int) Math.max(16, maxItems), itemTtl.toNanos(), waitNanos);
        this.productPages = new BoundedTtlSegment<>((int) Math.max(16, maxPages), pageTtl.toNanos(), waitNanos);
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
        Product cached = productById.getOrCompute(productId, id -> loader.apply(id)
                .filter(p -> p.status() == ProductStatus.ACTIVE)
                .orElse(null));
        return Optional.ofNullable(cached);
    }

    @Override
    public ProductPage getOrLoadPage(String query, int page, int size, Supplier<ProductPage> loader) {
        String normalized = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (!enabled || page > 9) {
            return loader.get();
        }
        String key = normalized + "|" + page + "|" + size;
        return productPages.getOrCompute(key, k -> loader.get());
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

    public int inFlightCount() {
        return productById.inFlightSize() + productPages.inFlightSize();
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
        private static final class Flight<V> {
            final CompletableFuture<V> future = new CompletableFuture<>();
        }

        private final Object publishMonitor = new Object();
        private final ConcurrentHashMap<K, Entry<V>> map = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<K, Flight<V>> inFlight = new ConcurrentHashMap<>();
        private final int maxSize;
        private final long ttlNanos;
        private final long flightWaitNanos;
        private final LongAdder hitCount = new LongAdder();
        private final LongAdder missCount = new LongAdder();
        private final LongAdder evictionCount = new LongAdder();
        private final AtomicBoolean evicting = new AtomicBoolean(false);

        BoundedTtlSegment(int maxSize, long ttlNanos, long flightWaitNanos) {
            this.maxSize = maxSize;
            this.ttlNanos = ttlNanos;
            this.flightWaitNanos = flightWaitNanos;
        }

        V getIfPresent(K key) {
            long now = System.nanoTime();
            Entry<V> entry = map.get(key);
            if (entry == null) {
                missCount.increment();
                return null;
            }
            if (now - entry.writtenAtNanos > ttlNanos) {
                synchronized (publishMonitor) {
                    if (map.remove(key, entry)) {
                        evictionCount.increment();
                    }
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

            Flight<V> existingFlight = null;
            Flight<V> myFlight = null;
            // Short memory-only critical section: NEVER performs JDBC or waits on futures inside publishMonitor!
            synchronized (publishMonitor) {
                long checkTime = System.nanoTime();
                Entry<V> recheck = map.get(key);
                if (recheck != null && (checkTime - recheck.writtenAtNanos) <= ttlNanos) {
                    recheck.lastAccessNanos = checkTime;
                    hitCount.increment();
                    return recheck.value;
                }
                existingFlight = inFlight.get(key);
                if (existingFlight == null) {
                    myFlight = new Flight<>();
                    inFlight.put(key, myFlight);
                }
            }

            if (existingFlight != null) {
                return awaitSharedFlight(key, existingFlight, loader);
            }

            try {
                // Execute JDBC / repository loader completely OUTSIDE publishMonitor (H04 Invariant 1)
                V value = loader.apply(key);
                missCount.increment();
                boolean shouldEvictCapacity = false;
                synchronized (publishMonitor) {
                    // Atomic check-and-publish (H04 Invariant 2):
                    // `inFlight.remove(key, myFlight)` returns true IF AND ONLY IF no invalidation or newer put
                    // detached `myFlight` while `loader.apply(key)` was executing.
                    boolean stillValidGeneration = inFlight.remove(key, myFlight);
                    if (stillValidGeneration && value != null) {
                        long writeTime = System.nanoTime();
                        map.put(key, new Entry<>(value, writeTime, writeTime));
                        shouldEvictCapacity = map.size() > maxSize;
                    }
                }
                if (shouldEvictCapacity) {
                    evictIfOverCapacity();
                }
                myFlight.future.complete(value);
                return value;
            } catch (Throwable ex) {
                synchronized (publishMonitor) {
                    inFlight.remove(key, myFlight);
                }
                myFlight.future.completeExceptionally(ex);
                if (ex instanceof RuntimeException runtimeEx) {
                    throw runtimeEx;
                }
                if (ex instanceof Error err) {
                    throw err;
                }
                throw new RuntimeException(ex);
            }
        }

        private V awaitSharedFlight(K key, Flight<V> flight, Function<K, V> loader) {
            try {
                V shared = flight.future.get(flightWaitNanos, TimeUnit.NANOSECONDS);
                if (shared != null) {
                    hitCount.increment();
                } else {
                    missCount.increment();
                }
                return shared;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for in-flight product cache load", ex);
            } catch (TimeoutException ex) {
                log.warn("Timed out waiting for shared cache flight on key={}, executing direct DB load", key);
                missCount.increment();
                return loader.apply(key);
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof RuntimeException runtimeEx) {
                    throw runtimeEx;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw new RuntimeException(cause);
            }
        }

        void put(K key, V value) {
            boolean shouldEvictCapacity = false;
            synchronized (publishMonitor) {
                inFlight.remove(key);
                if (value == null) {
                    map.remove(key);
                } else {
                    long now = System.nanoTime();
                    map.put(key, new Entry<>(value, now, now));
                    shouldEvictCapacity = map.size() > maxSize;
                }
            }
            if (shouldEvictCapacity) {
                evictIfOverCapacity();
            }
        }

        void invalidate(K key) {
            synchronized (publishMonitor) {
                inFlight.remove(key);
                map.remove(key);
            }
        }

        void invalidateAll(Collection<K> keys) {
            synchronized (publishMonitor) {
                for (K key : keys) {
                    inFlight.remove(key);
                    map.remove(key);
                }
            }
        }

        void invalidateAll() {
            synchronized (publishMonitor) {
                inFlight.clear();
                map.clear();
            }
        }

        long estimatedSize() {
            return map.size();
        }

        int inFlightSize() {
            return inFlight.size();
        }

        private void evictIfOverCapacity() {
            if (map.size() <= maxSize || !evicting.compareAndSet(false, true)) {
                return;
            }
            try {
                long now = System.nanoTime();
                for (Map.Entry<K, Entry<V>> item : map.entrySet()) {
                    if (now - item.getValue().writtenAtNanos > ttlNanos) {
                        synchronized (publishMonitor) {
                            if (map.remove(item.getKey(), item.getValue())) {
                                evictionCount.increment();
                            }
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
                                synchronized (publishMonitor) {
                                    if (map.remove(e.getKey(), e.getValue())) {
                                        evictionCount.increment();
                                    }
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
