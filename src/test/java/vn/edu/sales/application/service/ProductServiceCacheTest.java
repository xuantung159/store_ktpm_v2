package vn.edu.sales.application.service;

import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.InventoryStore;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.services.ProductService;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductServiceCacheTest {

    private final Product active = new Product(1L, "SKU-1", "Bàn phím", "", new BigDecimal("100"), 3,
            ProductStatus.ACTIVE, 0L);

    @Test
    void detailIsReadFromDatabaseOnceThenServedFromCache() {
        CountingRepository repository = new CountingRepository(active);
        InMemoryCache cache = new InMemoryCache();
        ProductService service = service(repository, cache);

        assertThat(service.getById(1L)).isEqualTo(active);
        assertThat(service.getById(1L)).isEqualTo(active);

        assertThat(repository.findByIdCalls.get()).isEqualTo(1);
        assertThat(cache.products).containsKey(1L);
    }

    @Test
    void inactiveOrMissingProductsAreNeitherServedNorCached() {
        Product inactive = active.inactive();
        CountingRepository repository = new CountingRepository(inactive);
        InMemoryCache cache = new InMemoryCache();
        cache.products.put(1L, inactive); // bản cache lạc hậu cũng không được trả ra
        ProductService service = service(repository, cache);

        assertThatThrownBy(() -> service.getById(1L)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.getById(99L)).isInstanceOf(ResourceNotFoundException.class);
        assertThat(cache.products).doesNotContainKey(99L);
    }

    @Test
    void searchPagesAreCachedPerGenerationAndNormalizedQuery() {
        CountingRepository repository = new CountingRepository(active);
        InMemoryCache cache = new InMemoryCache();
        ProductService service = service(repository, cache);

        service.search("  phím ", 0, 20);
        service.search("phím", 0, 20);
        assertThat(repository.searchCalls.get()).isEqualTo(1);

        service.search("phím", 1, 20);
        assertThat(repository.searchCalls.get()).isEqualTo(2);

        cache.evictProducts(List.of(1L)); // sản phẩm thay đổi -> generation mới
        service.search("phím", 0, 20);
        assertThat(repository.searchCalls.get()).isEqualTo(3);
    }

    @Test
    void invalidPaginationIsRejectedBeforeTouchingTheCache() {
        InMemoryCache cache = new InMemoryCache();
        ProductService service = service(new CountingRepository(active), cache);

        assertThatThrownBy(() -> service.search("", 0, 101)).isInstanceOf(IllegalArgumentException.class);
        assertThat(cache.pages).isEmpty();
    }

    private ProductService service(ProductRepository repository, ProductCatalogCache cache) {
        TransactionRunner direct = new TransactionRunner() {
            @Override public <T> T execute(java.util.function.Supplier<T> work) { return work.get(); }
        };
        InventoryStore noInventory = new InventoryStore() {
            @Override public void record(Long productId, Long orderId, String type, int change, int before,
                                         int after, String reference, String note, Long actorUserId) { }
            @Override public List<Movement> byProduct(Long productId) { return List.of(); }
        };
        return new ProductService(repository, noInventory, direct, null, cache);
    }

    static final class InMemoryCache implements ProductCatalogCache {
        final Map<Long, Product> products = new HashMap<>();
        final Map<String, ProductPage> pages = new HashMap<>();
        long generation;

        @Override public Optional<Product> getProduct(Long id) { return Optional.ofNullable(products.get(id)); }
        @Override public void putProduct(Product product) { products.put(product.id(), product); }
        @Override public long listGeneration() { return generation; }
        @Override public Optional<ProductPage> getPage(long gen, String q, int page, int size) {
            return Optional.ofNullable(pages.get(gen + "|" + q + "|" + page + "|" + size));
        }
        @Override public void putPage(long gen, String q, int page, int size, ProductPage value) {
            pages.put(gen + "|" + q + "|" + page + "|" + size, value);
        }
        @Override public void evictProducts(Collection<Long> ids) {
            ids.forEach(products::remove);
            generation++;
        }
    }

    private static final class CountingRepository implements ProductRepository {
        private final Product product;
        final AtomicInteger findByIdCalls = new AtomicInteger();
        final AtomicInteger searchCalls = new AtomicInteger();

        CountingRepository(Product product) { this.product = product; }

        @Override public Optional<Product> findById(Long id) {
            findByIdCalls.incrementAndGet();
            return product.id().equals(id) ? Optional.of(product) : Optional.empty();
        }
        @Override public ProductPage searchActive(String query, int page, int size) {
            searchCalls.incrementAndGet();
            return new ProductPage(List.of(product), page, size, 1, 1);
        }
        @Override public Product save(Product p) { return p; }
        @Override public List<Product> findAllActive() { return List.of(product); }
        @Override public List<Product> findAllByIdsForUpdate(List<Long> ids) { return List.of(product); }
        @Override public List<Product> saveAll(List<Product> products) { return products; }
        @Override public boolean existsBySku(String sku) { return false; }
    }
}
