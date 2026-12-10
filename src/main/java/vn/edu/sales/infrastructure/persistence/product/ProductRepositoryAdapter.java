package vn.edu.sales.infrastructure.persistence.product;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.infrastructure.persistence.ReplicaHealthMonitor;

import java.util.List;
import java.util.Optional;

@Repository
public class ProductRepositoryAdapter implements ProductRepository {
    private final SpringDataProductRepository repository;
    private final ReplicaHealthMonitor replicaMonitor;

    public ProductRepositoryAdapter(SpringDataProductRepository repository) {
        this(repository, null);
    }

    @Autowired
    public ProductRepositoryAdapter(
            SpringDataProductRepository repository,
            @Autowired(required = false) ReplicaHealthMonitor replicaMonitor
    ) {
        this.repository = repository;
        this.replicaMonitor = replicaMonitor;
    }

    @Override
    public Product save(Product product) {
        ProductJpaEntity entity = new ProductJpaEntity(
                product.id(), product.sku(), product.name(), product.description(), product.price(),
                product.stockQuantity(), product.status(), product.version()
        );
        return toDomain(repository.saveAndFlush(entity));
    }

    @Override
    public List<Product> findAllActive() {
        return runEventualRead(() -> repository.findAllByStatusOrderByIdDesc(ProductStatus.ACTIVE).stream()
                .map(this::toDomain)
                .toList());
    }

    @Override
    public ProductPage searchActive(String query, int page, int size) {
        return runEventualRead(() -> queryActivePage(query, page, size));
    }

    /**
     * Strong consistency (PRIMARY): used by Admin product management UI immediately after
     * creating/editing products so lagged Replica data never hides Admin's own writes (H07.9.4).
     */
    @Override
    public ProductPage searchActiveStrong(String query, int page, int size) {
        return vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource
                .withStrongConsistency(() -> queryActivePage(query, page, size));
    }

    private ProductPage queryActivePage(String query, int page, int size) {
        String normalized = query == null ? "" : query.trim();
        var pageable = PageRequest.of(page, size);
        var result = normalized.isEmpty()
                ? repository.findByStatusOrderByIdDesc(ProductStatus.ACTIVE, pageable)
                : repository.searchByStatus(ProductStatus.ACTIVE, normalized, pageable);
        return new ProductPage(result.getContent().stream().map(this::toDomain).toList(),
                page, size, result.getTotalElements(), result.getTotalPages());
    }

    /**
     * Strong consistency (PRIMARY): single-product detail lookup & item cache reload after commit
     * must read from Primary so lagged Replica data can never poison InMemoryProductCache (F04.3.5)
     * and Admin immediately sees newly edited product state.
     */
    @Override
    public Optional<Product> findById(Long id) {
        return repository.findById(id).map(this::toDomain);
    }

    @Override
    public List<Product> findAllByIdsForUpdate(List<Long> ids) {
        return repository.findAllByIdsForUpdate(ids).stream().map(this::toDomain).toList();
    }

    @Override
    public List<Product> saveAll(List<Product> products) {
        List<ProductJpaEntity> entities = products.stream().map(product -> new ProductJpaEntity(
                product.id(), product.sku(), product.name(), product.description(), product.price(),
                product.stockQuantity(), product.status(), product.version())).toList();
        return repository.saveAllAndFlush(entities).stream().map(this::toDomain).toList();
    }

    @Override
    public boolean existsBySku(String sku) {
        return repository.existsBySku(sku);
    }

    public List<Product> findLowStockActive(int threshold, int limit) {
        var pageable = PageRequest.of(0, limit);
        return repository.findByStatusAndStockQuantityLessThanEqualOrderByStockQuantityAscIdAsc(
                        ProductStatus.ACTIVE, threshold, pageable)
                .stream()
                .map(this::toDomain)
                .toList();
    }

    private <T> T runEventualRead( java.util.function.Supplier<T> readOp) {
        if (replicaMonitor != null) {
            return replicaMonitor.executeEventualRead(readOp);
        }
        return readOp.get();
    }

    private Product toDomain(ProductJpaEntity entity) {
        return new Product(
                entity.getId(), entity.getSku(), entity.getName(), entity.getDescription(), entity.getPrice(),
                entity.getStockQuantity(), entity.getStatus(), entity.getVersion()
        );
    }
}
