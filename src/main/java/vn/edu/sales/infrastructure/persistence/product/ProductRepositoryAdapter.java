package vn.edu.sales.infrastructure.persistence.product;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;
import org.springframework.data.domain.PageRequest;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.util.List;
import java.util.Optional;

@Repository
public class ProductRepositoryAdapter implements ProductRepository {
    private final SpringDataProductRepository repository;
    private final ProductCatalogCache cache;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public ProductRepositoryAdapter(SpringDataProductRepository repository, ProductCatalogCache cache) {
        this(repository, cache, DatabaseCircuitBreakerGuard.noop());
    }

    /** Mọi thay đổi sản phẩm (admin, kho, đặt/hủy đơn) đều đi qua save/saveAll nên xóa cache tại đây. */
    @Autowired
    public ProductRepositoryAdapter(SpringDataProductRepository repository, ProductCatalogCache cache,
                                    DatabaseCircuitBreakerGuard dbGuard) {
        this.repository = repository;
        this.cache = cache;
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public Product save(Product product) {
        Product saved = dbGuard.execute(() -> {
            ProductJpaEntity entity = new ProductJpaEntity(
                    product.id(), product.sku(), product.name(), product.description(), product.price(),
                    product.stockQuantity(), product.status(), product.version()
            );
            return toDomain(repository.saveAndFlush(entity));
        });
        cache.evictProducts(List.of(saved.id()));
        return saved;
    }

    @Override
    public List<Product> findAllActive() {
        return dbGuard.execute(() -> repository.findAllByStatusOrderByIdDesc(ProductStatus.ACTIVE).stream()
                .map(this::toDomain)
                .toList());
    }

    @Override
    public ProductPage searchActive(String query, int page, int size) {
        String normalized = query == null ? "" : query.trim();
        return dbGuard.execute(() -> {
            var result = repository.searchByStatus(ProductStatus.ACTIVE, normalized, PageRequest.of(page, size));
            return new ProductPage(result.getContent().stream().map(this::toDomain).toList(),
                    page, size, result.getTotalElements(), result.getTotalPages());
        });
    }

    @Override
    public Optional<Product> findById(Long id) {
        return dbGuard.execute(() -> repository.findById(id).map(this::toDomain));
    }

    @Override
    public List<Product> findAllByIdsForUpdate(List<Long> ids) {
        return dbGuard.execute(() -> repository.findAllByIdsForUpdate(ids).stream().map(this::toDomain).toList());
    }

    @Override
    public List<Product> saveAll(List<Product> products) {
        List<Product> saved = dbGuard.execute(() -> {
            List<ProductJpaEntity> entities = products.stream().map(product -> new ProductJpaEntity(
                    product.id(), product.sku(), product.name(), product.description(), product.price(),
                    product.stockQuantity(), product.status(), product.version())).toList();
            return repository.saveAll(entities).stream().map(this::toDomain).toList();
        });
        cache.evictProducts(saved.stream().map(Product::id).toList());
        return saved;
    }

    @Override
    public boolean existsBySku(String sku) {
        return dbGuard.execute(() -> repository.existsBySku(sku));
    }

    private Product toDomain(ProductJpaEntity entity) {
        return new Product(
                entity.getId(), entity.getSku(), entity.getName(), entity.getDescription(), entity.getPrice(),
                entity.getStockQuantity(), entity.getStatus(), entity.getVersion()
        );
    }
}
