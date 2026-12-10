package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;

import java.util.List;

public class ProductQueryService {
    private final ProductRepository products;
    private final ProductReadCache cache;

    public ProductQueryService(ProductRepository products, ProductReadCache cache) {
        this.products = products;
        this.cache = cache;
    }

    public Product getById(Long id) {
        if (cache == null) {
            return loadActiveById(id);
        }
        return cache.getOrLoad(id, key -> products.findById(key).filter(p -> p.status() == ProductStatus.ACTIVE))
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sản phẩm: " + id));
    }

    public ProductPage search(String query, int page, int size) {
        String normalized = validateSearchParams(query, page, size);
        if (cache == null) {
            return products.searchActive(normalized, page, size);
        }
        return cache.getOrLoadPage(normalized, page, size, () -> products.searchActive(normalized, page, size));
    }

    public ProductPage searchStrong(String query, int page, int size) {
        String normalized = validateSearchParams(query, page, size);
        return products.searchActiveStrong(normalized, page, size);
    }

    private String validateSearchParams(String query, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("page phải >= 0 và size trong khoảng 1-100");
        }
        String normalized = query == null ? "" : query.trim();
        if (normalized.length() > 100) {
            throw new IllegalArgumentException("Từ khóa quá dài");
        }
        return normalized;
    }

    public List<Product> findLowStock(int threshold, int limit) {
        if (threshold < 0 || threshold > 10_000) {
            throw new IllegalArgumentException("threshold phải trong khoảng 0-10000");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit phải trong khoảng 1-100");
        }
        return products.findLowStockActive(threshold, limit);
    }

    private Product loadActiveById(Long id) {
        return products.findById(id)
                .filter(product -> product.status() == ProductStatus.ACTIVE)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy sản phẩm: " + id));
    }
}
