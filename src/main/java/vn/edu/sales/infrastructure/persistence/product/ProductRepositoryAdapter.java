package vn.edu.sales.infrastructure.persistence.product;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;
import org.springframework.data.domain.PageRequest;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductChange;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class ProductRepositoryAdapter implements ProductRepository {
    private final SpringDataProductRepository repository;
    private final ProductCatalogCache cache;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public ProductRepositoryAdapter(SpringDataProductRepository repository, ProductCatalogCache cache) {
        this(repository, cache, DatabaseCircuitBreakerGuard.noop());
    }

    /**
     * All product changes (admin, inventory, order placement/cancellation) go through save/saveAll,
     * so cache notifications are sent here.
     * The adapter tells the cache what kind of change occurred, so it does not have to invalidate
     * the list every time inventory is reduced.
     */
    @Autowired
    public ProductRepositoryAdapter(SpringDataProductRepository repository, ProductCatalogCache cache,
                                    DatabaseCircuitBreakerGuard dbGuard) {
        this.repository = repository;
        this.cache = cache;
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public Product save(Product product) {
        Product before = dbGuard.execute(() -> currentState(product.id()));
        Product saved = dbGuard.execute(() -> toDomain(repository.saveAndFlush(toEntity(product))));
        cache.onProductsChanged(Map.of(saved.id(), ProductChange.between(before, saved)));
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
        Map<Long, Product> before = new HashMap<>();
        List<Product> saved = dbGuard.execute(() -> {
            for (Product product : products) {
                Product current = currentState(product.id());
                if (current != null) before.put(product.id(), current);
            }
            return repository.saveAllAndFlush(products.stream().map(this::toEntity).toList()).stream()
                    .map(this::toDomain)
                    .toList();
        });
        Map<Long, ProductChange> changes = new LinkedHashMap<>();
        for (Product product : saved) {
            changes.merge(product.id(), ProductChange.between(before.get(product.id()), product),
                    ProductChange::strongest);
        }
        cache.onProductsChanged(changes);
        return saved;
    }

    @Override
    public boolean existsBySku(String sku) {
        return dbGuard.execute(() -> repository.existsBySku(sku));
    }

    /**
     * The current state for comparison. In an order-placement transaction, the products have already
     * been loaded (and locked) by findAllByIdsForUpdate, so findById retrieves them from the persistence
     * context without issuing an additional SQL query.
     */
    private Product currentState(Long id) {
        return id == null ? null : repository.findById(id).map(this::toDomain).orElse(null);
    }

    private ProductJpaEntity toEntity(Product product) {
        return new ProductJpaEntity(
                product.id(), product.sku(), product.name(), product.description(), product.price(),
                product.stockQuantity(), product.status(), product.version()
        );
    }

    private Product toDomain(ProductJpaEntity entity) {
        return new Product(
                entity.getId(), entity.getSku(), entity.getName(), entity.getDescription(), entity.getPrice(),
                entity.getStockQuantity(), entity.getStatus(), entity.getVersion()
        );
    }
}