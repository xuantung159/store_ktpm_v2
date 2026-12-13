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
import vn.edu.sales.domain.model.ProductStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisProductCatalogCacheTest {
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules().build();
    private final Product product = new Product(7L, "SKU-7", "Chuột", "Mô tả", new BigDecimal("199000.50"), 4,
            ProductStatus.ACTIVE, 2L);

    @AfterEach
    void clearTransactionState() {
        if (TransactionSynchronizationManager.isSynchronizationActive())
            TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    void roundTripsProductsAndPagesThroughJsonWithTtl() {
        FakeRedis redis = new FakeRedis();
        RedisProductCatalogCache cache = cache(redis.template);

        cache.putProduct(product);
        ProductPage page = new ProductPage(List.of(product), 0, 20, 1, 1);
        cache.putPage(0, "Chuột", 0, 20, page);

        assertThat(cache.getProduct(7L)).contains(product);
        assertThat(cache.getPage(0, "chuột ", 0, 20)).contains(page);
        assertThat(cache.getPage(1, "chuột", 0, 20)).isEmpty();
        verify(redis.values).set("test:product:7", redis.store.get("test:product:7"), Duration.ofMinutes(10));
    }

    @Test
    void queryTextCannotBreakOutOfTheKeyLayout() {
        RedisProductCatalogCache cache = cache(new FakeRedis().template);

        assertThat(cache.pageKey(3, "a:b *", 0, 20)).matches("test:list:3:0:20:[A-Za-z0-9_-]*");
    }

    @Test
    void redisFailuresFallBackSilently() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        when(template.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));
        RedisProductCatalogCache cache = cache(template);

        assertThat(cache.getProduct(7L)).isEmpty();
        assertThat(cache.listGeneration()).isNegative();
        assertThat(cache.getPage(-1, "", 0, 20)).isEmpty();
        assertThatCode(() -> {
            cache.putProduct(product);
            cache.putPage(0, "", 0, 20, new ProductPage(List.of(), 0, 20, 0, 0));
            cache.evictProducts(List.of(7L));
        }).doesNotThrowAnyException();
    }

    @Test
    void evictionOutsideTransactionDeletesDetailAndBumpsListGeneration() {
        FakeRedis redis = new FakeRedis();
        RedisProductCatalogCache cache = cache(redis.template);
        cache.putProduct(product);

        cache.evictProducts(List.of(7L));

        assertThat(cache.getProduct(7L)).isEmpty();
        assertThat(cache.listGeneration()).isEqualTo(1);
    }

    @Test
    void evictionInsideTransactionHappensOnlyAfterCommit() {
        FakeRedis redis = new FakeRedis();
        RedisProductCatalogCache cache = cache(redis.template);
        cache.putProduct(product);
        TransactionSynchronizationManager.initSynchronization();

        cache.evictProducts(List.of(7L));
        // Transaction chưa commit: chưa được chạm vào Redis.
        assertThat(cache.getProduct(7L)).contains(product);
        assertThat(cache.listGeneration()).isZero();

        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) sync.afterCommit();

        assertThat(cache.getProduct(7L)).isEmpty();
        assertThat(cache.listGeneration()).isEqualTo(1);
        verify(redis.template, times(1)).delete(List.of("test:product:7"));
    }

    private RedisProductCatalogCache cache(StringRedisTemplate template) {
        return new RedisProductCatalogCache(template, json, "test", Duration.ofMinutes(10), Duration.ofMinutes(1));
    }

    /** Redis giả lập trong bộ nhớ, đủ cho các lệnh adapter dùng. */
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
            when(template.delete(any(java.util.Collection.class))).thenAnswer(inv -> {
                java.util.Collection<String> keys = inv.getArgument(0);
                long removed = keys.stream().filter(k -> store.remove(k) != null).count();
                return removed;
            });
        }
    }
}