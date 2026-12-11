package vn.edu.sales.infrastructure.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RedisProductCatalogCacheCircuitBreakerTest {
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules().build();
    private final Product sample = new Product(1L, "CB-01", "Bàn phím", "Mô tả",
            new BigDecimal("250000"), 10, ProductStatus.ACTIVE, 1L);

    @Test
    @SuppressWarnings("unchecked")
    void opensAfterThresholdAndSkipsRedisCallsUntilRecovery() throws Exception {
        AtomicBoolean redisDown = new AtomicBoolean(true);
        AtomicInteger redisInvocations = new AtomicInteger();

        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        String serialized = json.writeValueAsString(sample);
        when(values.get(anyString())).thenAnswer(inv -> {
            redisInvocations.incrementAndGet();
            if (redisDown.get()) {
                throw new RedisConnectionFailureException("Connection refused");
            }
            return serialized;
        });

        CircuitBreaker breaker = CircuitBreaker.of("productCache-test", CircuitBreakerConfig.custom()
                .slidingWindowSize(5)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50.0f)
                .waitDurationInOpenState(Duration.ofMillis(80))
                .permittedNumberOfCallsInHalfOpenState(2)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build());

        RedisProductCatalogCache cache = new RedisProductCatalogCache(
                template, json, "test", Duration.ofMinutes(10), Duration.ofMinutes(1), breaker);

        // 5 lần đầu gọi Redis thất bại -> Circuit Breaker mở (OPEN).
        for (int i = 0; i < 5; i++) {
            assertThat(cache.getProduct(1L)).isEmpty();
        }
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(redisInvocations.get()).isEqualTo(5);

        // 20 lần tiếp theo bị chặn ngay tại breaker, không chạm tới Redis.
        for (int i = 0; i < 20; i++) {
            assertThat(cache.getProduct(1L)).isEmpty();
            assertThat(cache.listGeneration()).isEqualTo(-1L);
        }
        assertThat(redisInvocations.get()).isEqualTo(5);
        assertThat(breaker.getMetrics().getNumberOfNotPermittedCalls()).isEqualTo(40);

        // Redis phục hồi và hết thời gian mở -> HALF_OPEN -> CLOSED.
        redisDown.set(false);
        Thread.sleep(120);

        assertThat(cache.getProduct(1L)).contains(sample);
        assertThat(cache.getProduct(1L)).contains(sample);
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(redisInvocations.get()).isEqualTo(7);
    }

    @Test
    @SuppressWarnings("unchecked")
    void slowRedisCallsTripCircuitBreakerToOpen() {
        AtomicInteger redisInvocations = new AtomicInteger();
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(inv -> {
            redisInvocations.incrementAndGet();
            Thread.sleep(40);
            return null;
        });

        CircuitBreaker breaker = CircuitBreaker.of("productCache-slow", CircuitBreakerConfig.custom()
                .slidingWindowSize(4)
                .minimumNumberOfCalls(4)
                .slowCallRateThreshold(50.0f)
                .slowCallDurationThreshold(Duration.ofMillis(20))
                .waitDurationInOpenState(Duration.ofSeconds(10))
                .build());

        RedisProductCatalogCache cache = new RedisProductCatalogCache(
                template, json, "test", Duration.ofMinutes(10), Duration.ofMinutes(1), breaker);

        for (int i = 0; i < 4; i++) {
            assertThat(cache.getProduct(1L)).isEmpty();
        }
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        for (int i = 0; i < 10; i++) {
            assertThat(cache.getProduct(1L)).isEmpty();
        }
        assertThat(redisInvocations.get()).isEqualTo(4);
    }

    @Test
    @SuppressWarnings("unchecked")
    void corruptJsonDoesNotTripRedisCircuitBreaker() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenReturn("{invalid-json");

        CircuitBreaker breaker = CircuitBreaker.of("productCache-json", CircuitBreakerConfig.custom()
                .slidingWindowSize(5)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50.0f)
                .build());

        RedisProductCatalogCache cache = new RedisProductCatalogCache(
                template, json, "test", Duration.ofMinutes(10), Duration.ofMinutes(1), breaker);

        for (int i = 0; i < 6; i++) {
            assertThat(cache.getProduct(1L)).isEmpty();
        }
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();
    }
}
