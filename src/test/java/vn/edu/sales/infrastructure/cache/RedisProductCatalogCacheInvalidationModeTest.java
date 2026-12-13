package vn.edu.sales.infrastructure.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductChange;
import vn.edu.sales.domain.model.ProductStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisProductCatalogCacheInvalidationModeTest {
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules().build();
    private final Product mouse = new Product(7L, "SKU-7", "Chuột", "Mô tả", new BigDecimal("199000.50"), 4,
            ProductStatus.ACTIVE, 2L);
    private final Product keyboard = new Product(8L, "SKU-8", "Bàn phím", "Mô tả", new BigDecimal("500000"), 9,
            ProductStatus.ACTIVE, 1L);

    @AfterEach
    void clearTransactionState() {
        if (TransactionSynchronizationManager.isSynchronizationActive())
            TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    void modeParsingDefaultsToFullAndRejectsUnknownValues() {
        assertThat(CacheInvalidationMode.parse(null)).isEqualTo(CacheInvalidationMode.FULL);
        assertThat(CacheInvalidationMode.parse("  ")).isEqualTo(CacheInvalidationMode.FULL);
        assertThat(CacheInvalidationMode.parse("full")).isEqualTo(CacheInvalidationMode.FULL);
        assertThat(CacheInvalidationMode.parse(" Selective ")).isEqualTo(CacheInvalidationMode.SELECTIVE);
        assertThatThrownBy(() -> CacheInvalidationMode.parse("partial"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("partial");
    }

    @Test
    void legacyConstructorKeepsPhase1FullMode() {
        RedisProductCatalogCache cache = new RedisProductCatalogCache(new FakeRedis().template, json, "test",
                Duration.ofMinutes(10), Duration.ofMinutes(1));
        assertThat(cache.mode()).isEqualTo(CacheInvalidationMode.FULL);
    }

    @Test
    void selectiveKeepsListPagesWhenOnlyStockQuantityChanges() {
        FakeRedis redis = new FakeRedis();
        RedisProductCatalogCache cache = cache(redis.template, CacheInvalidationMode.SELECTIVE);
        ProductPage page = new ProductPage(List.of(mouse), 0, 20, 1, 1);
        cache.putProduct(mouse);
        long generation = cache.listGeneration();
        cache.putPage(generation, "", 0, 20, page);

        cache.onProductsChanged(Map.of(7L, ProductChange.STOCK_QUANTITY));

        assertThat(cache.getProduct(7L)).isEmpty();
        assertThat(cache.listGeneration()).isEqualTo(generation);
        assertThat(cache.getPage(generation, "", 0, 20)).contains(page);
    }

    @Test
    void fullModeInvalidatesTheListEvenForAStockOnlyChange() {
        FakeRedis redis = new FakeRedis();
        RedisProductCatalogCache cache = cache(redis.template, CacheInvalidationMode.FULL);
        ProductPage page = new ProductPage(List.of(mouse), 0, 20, 1, 1);
        long generation = cache.listGeneration();
        cache.putPage(generation, "", 0, 20, page);

        cache.onProductsChanged(Map.of(7L, ProductChange.STOCK_QUANTITY));

        assertThat(cache.listGeneration()).isEqualTo(generation + 1);
        assertThat(cache.getPage(cache.listGeneration(), "", 0, 20)).isEmpty();
    }

    @Test
    void selectiveInvalidatesTheListWhenCatalogOrAvailabilityChanges() {
        for (ProductChange change : List.of(ProductChange.CATALOG, ProductChange.AVAILABILITY)) {
            FakeRedis redis = new FakeRedis();
            RedisProductCatalogCache cache = cache(redis.template, CacheInvalidationMode.SELECTIVE);
            cache.putProduct(mouse);

            cache.onProductsChanged(Map.of(7L, change));

            assertThat(cache.getProduct(7L)).as(change.name()).isEmpty();
            assertThat(cache.listGeneration()).as(change.name()).isEqualTo(1);
        }
    }

    @Test
    void selectiveStillDropsTheDetailWhenNothingActuallyChanged() {
        FakeRedis redis = new FakeRedis();
        RedisProductCatalogCache cache = cache(redis.template, CacheInvalidationMode.SELECTIVE);
        cache.putProduct(mouse);

        cache.onProductsChanged(Map.of(7L, ProductChange.NONE));

        assertThat(cache.getProduct(7L)).isEmpty();
        assertThat(cache.listGeneration()).isZero();
    }

    @Test
    void oneBatchBumpsTheGenerationOnceWhenAnyProductNeedsIt() {
        FakeRedis redis = new FakeRedis();
        RedisProductCatalogCache cache = cache(redis.template, CacheInvalidationMode.SELECTIVE);
        cache.putProduct(mouse);
        cache.putProduct(keyboard);
        Map<Long, ProductChange> changes = new LinkedHashMap<>();
        changes.put(7L, ProductChange.STOCK_QUANTITY);
        changes.put(8L, ProductChange.AVAILABILITY);

        cache.onProductsChanged(changes);

        assertThat(cache.getProduct(7L)).isEmpty();
        assertThat(cache.getProduct(8L)).isEmpty();
        assertThat(cache.listGeneration()).isEqualTo(1);
    }

    @Test
    void selectiveStockOnlyChangeInsideTransactionDropsDetailAfterCommitAndNeverTouchesTheList() {
        FakeRedis redis = new FakeRedis();
        RedisProductCatalogCache cache = cache(redis.template, CacheInvalidationMode.SELECTIVE);
        cache.putProduct(mouse);
        TransactionSynchronizationManager.initSynchronization();

        cache.onProductsChanged(Map.of(7L, ProductChange.STOCK_QUANTITY));
        assertThat(cache.getProduct(7L)).contains(mouse);
        assertThat(cache.listGeneration()).isZero();
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) sync.afterCommit();

        assertThat(cache.getProduct(7L)).isEmpty();
        assertThat(cache.listGeneration()).isZero();
        verify(redis.template, times(1)).delete(List.of("test:product:7"));
    }

    @Test
    void selectiveCatalogChangeInsideTransactionBumpsTheListOnlyAfterCommit() {
        FakeRedis redis = new FakeRedis();
        RedisProductCatalogCache cache = cache(redis.template, CacheInvalidationMode.SELECTIVE);
        TransactionSynchronizationManager.initSynchronization();

        cache.onProductsChanged(Map.of(7L, ProductChange.CATALOG));
        assertThat(cache.listGeneration()).isZero();
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) sync.afterCommit();

        assertThat(cache.listGeneration()).isEqualTo(1);
    }

    @Test
    void redisFailuresDoNotBreakWrites() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        when(template.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));
        RedisProductCatalogCache cache = cache(template, CacheInvalidationMode.SELECTIVE);

        assertThatCode(() -> {
            cache.onProductsChanged(Map.of(7L, ProductChange.CATALOG));
            cache.onProductsChanged(Map.of(7L, ProductChange.STOCK_QUANTITY));
            cache.onProductsChanged(Map.of());
            cache.onProductsChanged(null);
        }).doesNotThrowAnyException();
    }

    private RedisProductCatalogCache cache(StringRedisTemplate template, CacheInvalidationMode mode) {
        return new RedisProductCatalogCache(template, json, "test", Duration.ofMinutes(10), Duration.ofMinutes(1), mode);
    }

    /** In-memory Redis mock that supports the commands used by the adapter. */
    @SuppressWarnings("unchecked")
    private static final class FakeRedis {
        final Map<String, String> store = new HashMap<>();
        final StringRedisTemplate template = mock(StringRedisTemplate.class);
        final ValueOperations<String, String> values = mock(ValueOperations.class);

        FakeRedis() {
            when(template.opsForValue()).thenReturn(values);
            when(values.get(anyString())).thenAnswer(inv -> store.get(inv.<String>getArgument(0)));
            org.mockito.Mockito.doAnswer(inv -> store.put(inv.getArgument(0), inv.getArgument(1)))
                    .when(values).set(anyString(), anyString(), any(Duration.class));
            when(values.increment(anyString())).thenAnswer(inv -> {
                long next = Long.parseLong(store.getOrDefault(inv.<String>getArgument(0), "0")) + 1;
                store.put(inv.getArgument(0), Long.toString(next));
                return next;
            });
            when(template.delete(any(Collection.class))).thenAnswer(inv -> {
                Collection<String> keys = inv.getArgument(0);
                return keys.stream().filter(k -> store.remove(k) != null).count();
            });
        }
    }
}