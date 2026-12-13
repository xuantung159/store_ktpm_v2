package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductChange;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

/**
 * Read cache for the public product catalog (list/search and details).
 */
public interface ProductCatalogCache {

    Optional<Product> getProduct(Long id);

    void putProduct(Product product);

    long listGeneration();

    Optional<ProductPage> getPage(long generation, String query, int page, int size);

    void putPage(long generation, String query, int page, int size, ProductPage value);

    /**
     * Evict product details and invalidate the entire list cache.
     */
    void evictProducts(Collection<Long> productIds);

    default void onProductsChanged(Map<Long, ProductChange> changes) {
        evictProducts(changes.keySet());
    }

    /** Used when caching is disabled or in unit tests. */
    ProductCatalogCache NONE = new ProductCatalogCache() {
        @Override public Optional<Product> getProduct(Long id) { return Optional.empty(); }
        @Override public void putProduct(Product product) { }
        @Override public long listGeneration() { return 0; }
        @Override public Optional<ProductPage> getPage(long generation, String query, int page, int size) { return Optional.empty(); }
        @Override public void putPage(long generation, String query, int page, int size, ProductPage value) { }
        @Override public void evictProducts(Collection<Long> productIds) { }
    };
}