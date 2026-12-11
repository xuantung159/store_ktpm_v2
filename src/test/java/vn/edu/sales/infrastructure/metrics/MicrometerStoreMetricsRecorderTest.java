package vn.edu.sales.infrastructure.metrics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.infrastructure.cache.RedisProductCatalogCache;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MicrometerStoreMetricsRecorderTest {
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules().build();

    @Test
    void recordsOrderAndAuthBusinessMetrics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerStoreMetricsRecorder recorder = new MicrometerStoreMetricsRecorder(registry);

        // Baseline counters initialized at 0
        assertThat(registry.get(MicrometerStoreMetricsRecorder.ORDERS_PLACED).counter().count()).isZero();
        assertThat(registry.get(MicrometerStoreMetricsRecorder.AUTH_REGISTRATIONS).counter().count()).isZero();
        assertThat(registry.get(MicrometerStoreMetricsRecorder.AUTH_LOGIN_ATTEMPTS)
                .tag("outcome", "success").counter().count()).isZero();

        recorder.recordOrderCreated(new BigDecimal("250000"));
        recorder.recordOrderCreated(new BigDecimal("150000.50"));
        recorder.recordOrderStatusChanged(OrderStatus.PENDING, OrderStatus.CONFIRMED);
        recorder.recordOrderStatusChanged(OrderStatus.CONFIRMED, OrderStatus.CONFIRMED); // no-op
        recorder.recordAuthRegistration();
        recorder.recordAuthLogin("success");
        recorder.recordAuthLogin("invalid_credentials");
        recorder.recordAuthLogin("throttled");

        assertThat(registry.get(MicrometerStoreMetricsRecorder.ORDERS_PLACED).counter().count()).isEqualTo(2.0);
        assertThat(registry.get(MicrometerStoreMetricsRecorder.ORDERS_REVENUE).counter().count()).isEqualTo(400000.5);
        assertThat(registry.get(MicrometerStoreMetricsRecorder.ORDERS_STATUS_TRANSITIONS)
                .tag("from", "PENDING").tag("to", "CONFIRMED").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MicrometerStoreMetricsRecorder.AUTH_REGISTRATIONS).counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MicrometerStoreMetricsRecorder.AUTH_LOGIN_ATTEMPTS)
                .tag("outcome", "success").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MicrometerStoreMetricsRecorder.AUTH_LOGIN_ATTEMPTS)
                .tag("outcome", "invalid_credentials").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(MicrometerStoreMetricsRecorder.AUTH_LOGIN_ATTEMPTS)
                .tag("outcome", "throttled").counter().count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordsRedisCacheHitMissErrorCircuitOpenAndEvictionMetrics() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);

        Product sample = new Product(1L, "MON-01", "Màn hình", "Mô tả",
                new BigDecimal("3500000"), 5, ProductStatus.ACTIVE, 1L);
        String serialized = json.writeValueAsString(sample);

        when(values.get("mon:product:1")).thenReturn(serialized, (String) null);
        when(values.get("mon:product:2")).thenThrow(new RedisConnectionFailureException("Redis down"));
        when(values.increment(anyString())).thenReturn(1L);

        CircuitBreaker breaker = CircuitBreaker.of("productCache-metrics", CircuitBreakerConfig.custom()
                .slidingWindowSize(2)
                .minimumNumberOfCalls(2)
                .failureRateThreshold(50.0f)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .build());

        RedisProductCatalogCache cache = new RedisProductCatalogCache(
                template, json, "mon", Duration.ofMinutes(10), Duration.ofMinutes(1), breaker, registry);

        // 1 hit + 1 miss
        assertThat(cache.getProduct(1L)).contains(sample);
        assertThat(cache.getProduct(1L)).isEmpty();
        // 1 eviction success
        cache.evictProducts(List.of(1L));
        // 1 error -> sliding window [ok, fail] = 50% -> trip breaker to OPEN
        assertThat(cache.getProduct(2L)).isEmpty();
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        // Next calls blocked by circuit breaker
        assertThat(cache.getProduct(1L)).isEmpty();
        assertThat(cache.listGeneration()).isEqualTo(-1L);
        cache.evictProducts(List.of(1L));

        assertThat(registry.get(RedisProductCatalogCache.CACHE_REQUESTS_METRIC)
                .tag("cache", "product_detail").tag("outcome", "hit").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(RedisProductCatalogCache.CACHE_REQUESTS_METRIC)
                .tag("cache", "product_detail").tag("outcome", "miss").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(RedisProductCatalogCache.CACHE_REQUESTS_METRIC)
                .tag("cache", "product_detail").tag("outcome", "error").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(RedisProductCatalogCache.CACHE_REQUESTS_METRIC)
                .tag("cache", "product_detail").tag("outcome", "circuit_open").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(RedisProductCatalogCache.CACHE_REQUESTS_METRIC)
                .tag("cache", "product_list").tag("outcome", "circuit_open").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(RedisProductCatalogCache.CACHE_EVICTIONS_METRIC)
                .tag("outcome", "success").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(RedisProductCatalogCache.CACHE_EVICTIONS_METRIC)
                .tag("outcome", "circuit_open").counter().count()).isEqualTo(1.0);
    }
}
