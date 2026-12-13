package vn.edu.sales.infrastructure.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductChange;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

public class RedisProductCatalogCache implements ProductCatalogCache {
    public static final String CACHE_REQUESTS_METRIC = "store.cache.requests";
    public static final String CACHE_EVICTIONS_METRIC = "store.cache.evictions";
    private static final String CACHE_DETAIL = "product_detail";
    private static final String CACHE_LIST = "product_list";

    private static final Logger log = LoggerFactory.getLogger(RedisProductCatalogCache.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String prefix;
    private final Duration detailTtl;
    private final Duration listTtl;
    private final CacheInvalidationMode mode;
    private final CircuitBreaker circuitBreaker;
    private final MeterRegistry meterRegistry;

    public RedisProductCatalogCache(StringRedisTemplate redis, ObjectMapper json, String prefix,
                                    Duration detailTtl, Duration listTtl) {
        this(redis, json, prefix, detailTtl, listTtl, CacheInvalidationMode.FULL, null, null);
    }

    public RedisProductCatalogCache(StringRedisTemplate redis, ObjectMapper json, String prefix,
                                    Duration detailTtl, Duration listTtl, CacheInvalidationMode mode) {
        this(redis, json, prefix, detailTtl, listTtl, mode, null, null);
    }

    public RedisProductCatalogCache(StringRedisTemplate redis, ObjectMapper json, String prefix,
                                    Duration detailTtl, Duration listTtl, CircuitBreaker circuitBreaker) {
        this(redis, json, prefix, detailTtl, listTtl, CacheInvalidationMode.FULL, circuitBreaker, null);
    }

    public RedisProductCatalogCache(StringRedisTemplate redis, ObjectMapper json, String prefix,
                                    Duration detailTtl, Duration listTtl, CircuitBreaker circuitBreaker,
                                    MeterRegistry meterRegistry) {
        this(redis, json, prefix, detailTtl, listTtl, CacheInvalidationMode.FULL, circuitBreaker, meterRegistry);
    }

    public RedisProductCatalogCache(StringRedisTemplate redis, ObjectMapper json, String prefix,
                                    Duration detailTtl, Duration listTtl, CacheInvalidationMode mode,
                                    CircuitBreaker circuitBreaker, MeterRegistry meterRegistry) {
        this.redis = Objects.requireNonNull(redis);
        this.json = Objects.requireNonNull(json);
        this.prefix = prefix == null || prefix.isBlank() ? "store" : prefix.trim();
        this.detailTtl = requirePositive(detailTtl, "detailTtl");
        this.listTtl = requirePositive(listTtl, "listTtl");
        this.mode = Objects.requireNonNull(mode, "mode");
        this.circuitBreaker = circuitBreaker;
        this.meterRegistry = meterRegistry;
        log.info("Redis product cache: invalidation-mode={}", this.mode.name().toLowerCase(Locale.ROOT));
    }

    @Override
    public Optional<Product> getProduct(Long id) {
        return read(productKey(id), Product.class, CACHE_DETAIL);
    }

    @Override
    public void putProduct(Product product) {
        if (product == null || product.id() == null) return;
        write(productKey(product.id()), product, detailTtl);
    }

    @Override
    public long listGeneration() {
        try {
            Supplier<Long> operation = () -> {
                String value = redis.opsForValue().get(generationKey());
                return value == null ? 0L : Long.parseLong(value);
            };
            return circuitBreaker == null ? operation.get() : circuitBreaker.executeSupplier(operation);
        } catch (CallNotPermittedException open) {
            log.debug("Redis product cache: circuit breaker đang OPEN – bỏ qua đọc generation và dùng database");
            recordCacheRequest(CACHE_LIST, "circuit_open");
            return -1L;
        } catch (RuntimeException e) {
            warn("đọc generation", e);
            recordCacheRequest(CACHE_LIST, "error");
            return -1L;
        }
    }

    @Override
    public Optional<ProductPage> getPage(long generation, String query, int page, int size) {
        if (generation < 0) return Optional.empty();
        return read(pageKey(generation, query, page, size), ProductPage.class, CACHE_LIST);
    }

    @Override
    public void putPage(long generation, String query, int page, int size, ProductPage value) {
        if (generation < 0 || value == null) return;
        write(pageKey(generation, query, page, size), value, listTtl);
    }

    @Override
    public void evictProducts(Collection<Long> productIds) {
        scheduleEviction(distinctIds(productIds), true);
    }

    @Override
    public void onProductsChanged(Map<Long, ProductChange> changes) {
        if (changes == null || changes.isEmpty()) return;
        boolean invalidateList = mode == CacheInvalidationMode.FULL
                || changes.values().stream().filter(Objects::nonNull).anyMatch(ProductChange::invalidatesList);
        scheduleEviction(distinctIds(changes.keySet()), invalidateList);
    }

    private void scheduleEviction(List<Long> ids, boolean invalidateList) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            // Chỉ xóa sau khi commit, không chạm Redis khi transaction còn giữ khóa dòng.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictNow(ids, invalidateList);
                }
            });
        } else {
            evictNow(ids, invalidateList);
        }
    }

    private void evictNow(List<Long> ids, boolean invalidateList) {
        try {
            Supplier<Void> operation = () -> {
                if (!ids.isEmpty()) redis.delete(ids.stream().map(this::productKey).toList());
                if (invalidateList) redis.opsForValue().increment(generationKey());
                return null;
            };
            if (circuitBreaker == null) {
                operation.get();
            } else {
                circuitBreaker.executeSupplier(operation);
            }
            recordCacheEviction("success");
        } catch (CallNotPermittedException open) {
            log.debug("Redis product cache: circuit breaker đang OPEN – bỏ qua xóa cache và dùng database");
            recordCacheEviction("circuit_open");
        } catch (RuntimeException e) {
            warn("xóa cache", e);
            recordCacheEviction("error");
        }
    }

    private static List<Long> distinctIds(Collection<Long> productIds) {
        return productIds == null ? List.of() : productIds.stream().filter(Objects::nonNull).distinct().toList();
    }

    private <T> Optional<T> read(String key, Class<T> type, String cacheName) {
        String value;
        try {
            Supplier<String> operation = () -> redis.opsForValue().get(key);
            value = circuitBreaker == null ? operation.get() : circuitBreaker.executeSupplier(operation);
        } catch (CallNotPermittedException open) {
            log.debug("Redis product cache: circuit breaker đang OPEN – bỏ qua đọc {} và dùng database", key);
            recordCacheRequest(cacheName, "circuit_open");
            return Optional.empty();
        } catch (RuntimeException e) {
            warn("đọc " + key, e);
            recordCacheRequest(cacheName, "error");
            return Optional.empty();
        }
        if (value == null) {
            recordCacheRequest(cacheName, "miss");
            return Optional.empty();
        }
        try {
            Optional<T> decoded = Optional.of(json.readValue(value, type));
            recordCacheRequest(cacheName, "hit");
            return decoded;
        } catch (Exception e) {
            warn("giải mã " + key, e);
            recordCacheRequest(cacheName, "error");
            return Optional.empty();
        }
    }

    private void write(String key, Object value, Duration ttl) {
        final String payload;
        try {
            payload = json.writeValueAsString(value);
        } catch (Exception e) {
            warn("tuần tự hóa " + key, e);
            return;
        }
        executeRedis("ghi " + key, () -> {
            redis.opsForValue().set(key, payload, ttl);
            return null;
        }, null);
    }

    private <T> T executeRedis(String action, Supplier<T> operation, T fallback) {
        try {
            return circuitBreaker == null ? operation.get() : circuitBreaker.executeSupplier(operation);
        } catch (CallNotPermittedException open) {
            log.debug("Redis product cache: circuit breaker đang OPEN – bỏ qua {} và dùng database", action);
            return fallback;
        } catch (RuntimeException e) {
            warn(action, e);
            return fallback;
        }
    }

    CacheInvalidationMode mode() {
        return mode;
    }

    String productKey(Long id) {
        return prefix + ":product:" + id;
    }

    String generationKey() {
        return prefix + ":list:generation";
    }

    String pageKey(long generation, String query, int page, int size) {
        String normalized = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(normalized.getBytes(StandardCharsets.UTF_8));
        return prefix + ":list:" + generation + ":" + page + ":" + size + ":" + encoded;
    }

    private void recordCacheRequest(String cacheName, String outcome) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder(CACHE_REQUESTS_METRIC)
                .description("Số lượt đọc Redis product cache theo loại cache và kết quả")
                .tag("cache", cacheName)
                .tag("outcome", outcome)
                .register(meterRegistry)
                .increment();
    }

    private void recordCacheEviction(String outcome) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder(CACHE_EVICTIONS_METRIC)
                .description("Số lượt xóa/invalidating Redis product cache")
                .tag("outcome", outcome)
                .register(meterRegistry)
                .increment();
    }

    private void warn(String action, Exception e) {
        log.warn("Redis product cache: lỗi khi {} – dùng database thay thế ({})", action, e.toString());
    }

    private static Duration requirePositive(Duration ttl, String name) {
        if (ttl == null || ttl.isZero() || ttl.isNegative())
            throw new IllegalArgumentException(name + " phải > 0");
        return ttl;
    }
}