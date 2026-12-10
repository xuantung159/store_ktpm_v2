package vn.edu.sales.application.services;

import org.junit.jupiter.api.Test;
import vn.edu.sales.application.services.ProductService;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.ProductSearchStrategy;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.domain.model.Product;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Task 3.3: ProductService delegates searching to ProductSearchStrategy and checks keyset parameters. */
class ProductServiceSearchStrategyTest {
    private final RecordingStrategy strategy = new RecordingStrategy();
    private final RecordingRepository repository = new RecordingRepository();

    @Test
    void searchDelegatesToTheConfiguredStrategyWithTheNormalizedQuery() {
        ProductPage page = service(strategy).search("  laptop  ", 2, 10);

        assertThat(page).isSameAs(strategy.result);
        assertThat(strategy.calls).containsExactly("search:laptop:2:10");
        assertThat(repository.searchCalls).isZero();
    }

    @Test
    void searchAfterDelegatesAndNormalizesTheQuery() {
        ProductPage page = service(strategy).searchAfter(" dell ", 500L, 20);

        assertThat(page).isSameAs(strategy.result);
        assertThat(strategy.calls).containsExactly("after:dell:500:20");
    }

    @Test
    void withoutAStrategyOffsetSearchStillGoesThroughTheRepositoryLikePhase1() {
        ProductService phase1 = new ProductService(repository, null, direct(), null);

        assertThat(phase1.search("a", 0, 20)).isSameAs(repository.result);
        assertThat(repository.searchCalls).isEqualTo(1);
    }

    @Test
    void searchAfterRejectsInvalidArgumentsBeforeTouchingTheStrategy() {
        ProductService service = service(strategy);

        assertThatThrownBy(() -> service.searchAfter("", 0, 20)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("afterId");
        assertThatThrownBy(() -> service.searchAfter("", -1, 20)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.searchAfter("", 5, 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("size trong khoảng 1-100");
        assertThatThrownBy(() -> service.searchAfter("", 5, 101)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.searchAfter("x".repeat(101), 5, 20))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Từ khóa quá dài");
        assertThat(strategy.calls).isEmpty();
    }

    @Test
    void offsetSearchStillRejectsInvalidPaginationBeforeTouchingTheStrategy() {
        ProductService service = service(strategy);

        assertThatThrownBy(() -> service.search("a", -1, 20)).hasMessageContaining("page phải >= 0");
        assertThatThrownBy(() -> service.search("a", 0, 101)).hasMessageContaining("size trong khoảng 1-100");
        assertThat(strategy.calls).isEmpty();
    }

    private ProductService service(ProductSearchStrategy searchStrategy) {
        return new ProductService(repository, null, direct(), null, ProductCatalogCache.NONE, searchStrategy);
    }

    private static TransactionRunner direct() {
        return new TransactionRunner() {
            @Override
            public <T> T execute(Supplier<T> work) {
                return work.get();
            }
        };
    }

    private static final class RecordingStrategy implements ProductSearchStrategy {
        final ProductPage result = new ProductPage(List.of(), 0, 20, 0, 0);
        final List<String> calls = new ArrayList<>();

        @Override
        public ProductPage search(String query, int page, int size) {
            calls.add("search:" + query + ":" + page + ":" + size);
            return result;
        }

        @Override
        public ProductPage searchAfter(String query, long afterId, int size) {
            calls.add("after:" + query + ":" + afterId + ":" + size);
            return result;
        }
    }

    private static final class RecordingRepository implements ProductRepository {
        final ProductPage result = new ProductPage(List.of(), 0, 20, 0, 0);
        int searchCalls;

        @Override public ProductPage searchActive(String query, int page, int size) {
            searchCalls++;
            return result;
        }
        @Override public Product save(Product product) { return product; }
        @Override public List<Product> findAllActive() { return List.of(); }
        @Override public Optional<Product> findById(Long id) { return Optional.empty(); }
        @Override public List<Product> findAllByIdsForUpdate(List<Long> ids) { return List.of(); }
        @Override public List<Product> saveAll(List<Product> products) { return products; }
        @Override public boolean existsBySku(String sku) { return false; }
    }
}