package vn.edu.sales.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.ProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;
import vn.edu.sales.infrastructure.persistence.product.FullTextProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.product.LikeProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.product.ProductSearchMode;
import vn.edu.sales.infrastructure.persistence.product.SearchCountCache;

import java.time.Clock;
import java.time.Duration;

/**
 * Task 3.3: select the product search strategy. Defaults to {@code like} with no count caching,
 * matching Phase 1 behavior.
 */
@Configuration
public class ProductSearchConfig {
    private static final int MAX_CACHED_COUNTS = 1_000;

    @Bean
    ProductSearchStrategy productSearchStrategy(
            JdbcTemplate jdbc, ProductRepository products, DatabaseCircuitBreakerGuard dbGuard,
            @Value("${app.search.products.mode:like}") String mode,
            @Value("${app.search.products.count-cache-ttl:PT0S}") Duration countCacheTtl,
            @Value("${app.search.products.fulltext-min-token-size:3}") int minTokenSize,
            @Value("${spring.datasource.url:}") String datasourceUrl) {
        return create(jdbc, products, ProductSearchMode.parse(mode), countCacheTtl, minTokenSize,
                datasourceUrl, Clock.systemUTC(), dbGuard);
    }

    static ProductSearchStrategy create(JdbcTemplate jdbc, ProductRepository products, ProductSearchMode mode,
                                        Duration countCacheTtl, int minTokenSize, String datasourceUrl,
                                        Clock clock) {
        return create(jdbc, products, mode, countCacheTtl, minTokenSize, datasourceUrl, clock,
                DatabaseCircuitBreakerGuard.noop());
    }

    static ProductSearchStrategy create(JdbcTemplate jdbc, ProductRepository products, ProductSearchMode mode,
                                        Duration countCacheTtl, int minTokenSize, String datasourceUrl,
                                        Clock clock, DatabaseCircuitBreakerGuard dbGuard) {
        if (countCacheTtl == null || countCacheTtl.isNegative())
            throw new IllegalStateException("app.search.products.count-cache-ttl không được âm");
        if (minTokenSize < 1)
            throw new IllegalStateException("app.search.products.fulltext-min-token-size phải >= 1");
        LikeProductSearchStrategy like = new LikeProductSearchStrategy(jdbc, products,
                new SearchCountCache(countCacheTtl, clock, MAX_CACHED_COUNTS), dbGuard);
        if (mode == ProductSearchMode.LIKE) return like;
        if (datasourceUrl == null || !datasourceUrl.startsWith("jdbc:mysql:"))
            throw new IllegalStateException("PRODUCT_SEARCH_MODE=fulltext chỉ chạy trên MySQL (profile mysql), "
                    + "không chạy trên H2");
        return new FullTextProductSearchStrategy(jdbc, like,
                new SearchCountCache(countCacheTtl, clock, MAX_CACHED_COUNTS), minTokenSize, dbGuard);
    }
}