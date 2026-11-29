package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.Product;

import java.util.Collection;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

public interface ProductReadCache {
    Optional<Product> get(Long productId);

    Optional<Product> getOrLoad(Long productId, Function<Long, Optional<Product>> loader);

    ProductPage getOrLoadPage(String query, int page, int size, Supplier<ProductPage> loader);

    void put(Product product);

    void evict(Long productId);

    void evictAll(Collection<Long> productIds);

    void clear();

    CacheStats stats();

    record CacheStats(long hitCount, long missCount, long evictionCount, long estimatedSize, double hitRate) {
    }
}
