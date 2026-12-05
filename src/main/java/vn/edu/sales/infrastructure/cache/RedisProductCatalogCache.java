package vn.edu.sales.infrastructure.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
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

public class RedisProductCatalogCache implements ProductCatalogCache {
    private static final Logger log = LoggerFactory.getLogger(RedisProductCatalogCache.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String prefix;
    private final Duration detailTtl;
    private final Duration listTtl;
    private final CacheInvalidationMode mode;

    public RedisProductCatalogCache(StringRedisTemplate redis, ObjectMapper json, String prefix,
                                    Duration detailTtl, Duration listTtl) {
        this(redis, json, prefix, detailTtl, listTtl, CacheInvalidationMode.FULL);
    }

    public RedisProductCatalogCache(StringRedisTemplate redis, ObjectMapper json, String prefix,
                                    Duration detailTtl, Duration listTtl, CacheInvalidationMode mode) {
        this.redis = Objects.requireNonNull(redis);
        this.json = Objects.requireNonNull(json);
        this.prefix = prefix == null || prefix.isBlank() ? "store" : prefix.trim();
        this.detailTtl = requirePositive(detailTtl, "detailTtl");
        this.listTtl = requirePositive(listTtl, "listTtl");
        this.mode = Objects.requireNonNull(mode, "mode");
        log.info("Redis product cache: invalidation-mode={}", this.mode.name().toLowerCase(Locale.ROOT));
    }

    @Override
    public Optional<Product> getProduct(Long id) {
        return read(productKey(id), Product.class);
    }

    @Override
    public void putProduct(Product product) {
        if (product == null || product.id() == null) return;
        write(productKey(product.id()), product, detailTtl);
    }

    @Override
    public long listGeneration() {
        try {
            String value = redis.opsForValue().get(generationKey());
            return value == null ? 0 : Long.parseLong(value);
        } catch (RuntimeException e) {
            warn("đọc generation", e);
            return -1;
        }
    }

    @Override
    public Optional<ProductPage> getPage(long generation, String query, int page, int size) {
        if (generation < 0) return Optional.empty();
        return read(pageKey(generation, query, page, size), ProductPage.class);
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
            evictNow(ids, invalidateList);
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
            if (!ids.isEmpty()) redis.delete(ids.stream().map(this::productKey).toList());
            if (invalidateList) redis.opsForValue().increment(generationKey());
        } catch (RuntimeException e) {
            warn("xóa cache", e);
        }
    }

    private static List<Long> distinctIds(Collection<Long> productIds) {
        return productIds == null ? List.of() : productIds.stream().filter(Objects::nonNull).distinct().toList();
    }

    private <T> Optional<T> read(String key, Class<T> type) {
        try {
            String value = redis.opsForValue().get(key);
            return value == null ? Optional.empty() : Optional.of(json.readValue(value, type));
        } catch (Exception e) {
            warn("đọc " + key, e);
            return Optional.empty();
        }
    }

    private void write(String key, Object value, Duration ttl) {
        try {
            redis.opsForValue().set(key, json.writeValueAsString(value), ttl);
        } catch (Exception e) {
            warn("ghi " + key, e);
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

    private void warn(String action, Exception e) {
        log.warn("Redis product cache: lỗi khi {} – dùng database thay thế ({})", action, e.toString());
    }

    private static Duration requirePositive(Duration ttl, String name) {
        if (ttl == null || ttl.isZero() || ttl.isNegative())
            throw new IllegalArgumentException(name + " phải > 0");
        return ttl;
    }
}