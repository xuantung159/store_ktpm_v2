package vn.edu.sales.infrastructure.persistence;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.services.OrderService;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductChange;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/**
 * Task 3.1: every product write must report the correct change type to the cache, so selective mode
 * does not invalidate lists when only stock quantity changes, but does when the catalog changes
 * or a product becomes or ceases to be available.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:p31-change-notification;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false"
})
@Import(ProductChangeNotificationTest.RecordingConfig.class)
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class ProductChangeNotificationTest {
    private static final String BUYER = "buyer-p31@example.test";

    @Autowired JdbcTemplate jdbc;
    @Autowired ProductRepository products;
    @Autowired UserRepository users;
    @Autowired OrderService orders;
    @Autowired RecordingCache cache;

    private Product keyboard;

    @BeforeEach
    void prepare() {
        for (String table : List.of("inventory_movements", "cart_items", "order_items", "orders", "products", "users")) {
            jdbc.update("DELETE FROM " + table);
        }
        users.save(new User(null, BUYER, "test-only-hash", "Buyer", Role.CUSTOMER, UserStatus.ACTIVE, null));
        keyboard = products.save(new Product(null, "P31-KB", "Keyboard", "", new BigDecimal("100000"), 5,
                ProductStatus.ACTIVE, null));
        cache.notifications.clear();
    }

    @Test
    void creatingAProductIsACatalogChange() {
        Product created = products.save(new Product(null, "P31-NEW", "New", "", new BigDecimal("1"), 1,
                ProductStatus.ACTIVE, null));

        assertThat(cache.last()).containsExactly(entry(created.id(), ProductChange.CATALOG));
    }

    @Test
    void sellingWithoutSellingOutOnlyChangesStockQuantity() {
        orders.create(BUYER, "Receiver", "0900000000", "Address",
                List.of(new OrderService.CreateLine(keyboard.id(), 2)));

        assertThat(cache.notifications).hasSize(1);
        assertThat(cache.last()).containsExactly(entry(keyboard.id(), ProductChange.STOCK_QUANTITY));
    }

    @Test
    void sellingTheLastUnitsAndCancellingBothCrossTheSoldOutBoundary() {
        Order order = orders.create(BUYER, "Receiver", "0900000000", "Address",
                List.of(new OrderService.CreateLine(keyboard.id(), 5)));
        assertThat(cache.last()).containsExactly(entry(keyboard.id(), ProductChange.AVAILABILITY));

        orders.cancelMine(BUYER, order.id());
        assertThat(cache.last()).containsExactly(entry(keyboard.id(), ProductChange.AVAILABILITY));
    }

    @Test
    void adminEditsAreClassifiedByWhatActuallyChanged() {
        Product repriced = products.save(new Product(keyboard.id(), keyboard.sku(), keyboard.name(),
                keyboard.description(), new BigDecimal("120000"), 5, ProductStatus.ACTIVE, keyboard.version()));
        assertThat(cache.last()).containsExactly(entry(keyboard.id(), ProductChange.CATALOG));

        Product restocked = products.save(repriced.withStock(8));
        assertThat(cache.last()).containsExactly(entry(keyboard.id(), ProductChange.STOCK_QUANTITY));

        products.save(restocked.inactive());
        assertThat(cache.last()).containsExactly(entry(keyboard.id(), ProductChange.CATALOG));
    }

    @Test
    void saveAllReportsEachProductInOneNotification() {
        Product mouse = products.save(new Product(null, "P31-MS", "Mouse", "", new BigDecimal("50000"), 3,
                ProductStatus.ACTIVE, null));
        cache.notifications.clear();

        products.saveAll(List.of(keyboard.withStock(4), mouse.withStock(0)));

        assertThat(cache.notifications).hasSize(1);
        assertThat(cache.last()).containsOnly(
                entry(keyboard.id(), ProductChange.STOCK_QUANTITY),
                entry(mouse.id(), ProductChange.AVAILABILITY));
    }

    /** Records cache notifications; evictProducts is forbidden to ensure the adapter classifies changes. */
    static final class RecordingCache implements ProductCatalogCache {
        final List<Map<Long, ProductChange>> notifications = new CopyOnWriteArrayList<>();

        Map<Long, ProductChange> last() {
            return notifications.getLast();
        }

        @Override public Optional<Product> getProduct(Long id) { return Optional.empty(); }
        @Override public void putProduct(Product product) { }
        @Override public long listGeneration() { return 0; }
        @Override public Optional<ProductPage> getPage(long generation, String query, int page, int size) {
            return Optional.empty();
        }
        @Override public void putPage(long generation, String query, int page, int size, ProductPage value) { }
        @Override public void evictProducts(Collection<Long> productIds) {
            throw new AssertionError("Adapter phải dùng onProductsChanged để báo loại thay đổi");
        }
        @Override public void onProductsChanged(Map<Long, ProductChange> changes) {
            notifications.add(Map.copyOf(changes));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RecordingConfig {
        @Bean
        @Primary
        RecordingCache recordingProductCatalogCache() {
            return new RecordingCache();
        }
    }
}