package vn.edu.sales.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.lettuce.core.ClientOptions;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.infrastructure.cache.CacheInvalidationMode;
import vn.edu.sales.infrastructure.cache.RedisProductCatalogCache;

import java.time.Duration;

@Configuration
public class ProductCacheConfig {

    @Bean
    @ConditionalOnProperty(name = "app.cache.products.enabled", havingValue = "true")
    ProductCatalogCache redisProductCatalogCache(
            StringRedisTemplate redis, ObjectMapper objectMapper,
            CircuitBreakerRegistry circuitBreakerRegistry,
            CircuitBreakerProperties circuitBreakerProperties,
            ObjectProvider<MeterRegistry> meterRegistryProvider,
            @Value("${app.cache.products.key-prefix:store}") String prefix,
            @Value("${app.cache.products.detail-ttl:PT10M}") Duration detailTtl,
            @Value("${app.cache.products.list-ttl:PT1M}") Duration listTtl,
            @Value("${app.cache.products.invalidation-mode:full}") String invalidationMode) {
        CircuitBreaker breaker = circuitBreakerProperties.getProductCache().isEnabled()
                ? circuitBreakerRegistry.circuitBreaker(ResilienceConfig.PRODUCT_CACHE_BREAKER)
                : null;
        return new RedisProductCatalogCache(
                redis, objectMapper, prefix, detailTtl, listTtl,
                CacheInvalidationMode.parse(invalidationMode), breaker, meterRegistryProvider.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(ProductCatalogCache.class)
    ProductCatalogCache noProductCatalogCache() {
        return ProductCatalogCache.NONE;
    }

    /**
     * When Redis loses its connection, Lettuce queues commands until they time out by default.
     * Reject them immediately so requests fall back to the database instead of waiting for Redis.
     */
    @Bean
    LettuceClientConfigurationBuilderCustomizer failFastWhenRedisIsDown() {
        return builder -> builder.clientOptions(ClientOptions.builder()
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .build());
    }
}