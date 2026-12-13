package vn.edu.sales.infrastructure.persistence;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.ProductSearchStrategy;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.infrastructure.persistence.product.FullTextProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.product.LikeProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.product.SearchCountCache;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 3.3 on H2: the LIKE strategy (default) and keyset pagination. The full-text strategy requires MySQL
 * (MATCH ... AGAINST), so here only the fallback to LIKE is tested; MATCH is verified on MySQL
 * using performance/sql/e8_explain_product_search.sql.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:p33-search-strategy;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false"
})
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class ProductSearchStrategyIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired ProductRepository products;
    @Autowired ProductSearchStrategy strategy;

    @BeforeEach
    void prepare() {
        for (String table : List.of("inventory_movements", "cart_items", "order_items", "orders", "products", "users")) {
            jdbc.update("DELETE FROM " + table);
        }
        for (int i = 1; i <= 25; i++) {
            products.save(new Product(null, String.format("SRCH-%02d", i),
                    i % 2 == 0 ? "Laptop Dell " + i : "Chuột Logitech " + i, "Mô tả " + i,
                    new BigDecimal("1000"), 5, ProductStatus.ACTIVE, null));
        }
        for (int i = 1; i <= 3; i++) {
            products.save(new Product(null, "SRCH-X" + i, "Laptop cũ " + i, "", new BigDecimal("1000"), 0,
                    ProductStatus.INACTIVE, null));
        }
    }

    @Test
    void defaultStrategyIsTheLikeStrategy() {
        assertThat(org.springframework.aop.framework.AopProxyUtils.ultimateTargetClass(strategy))
                .isEqualTo(LikeProductSearchStrategy.class);
    }

    @Test
    void keysetChainReturnsTheSameRowsAndTotalsAsOffsetPagesForEveryQuery() {
        for (String query : new String[]{"", "laptop", "Chuột", "SRCH-1", "dell 2", "zzz"}) {
            for (int size : new int[]{1, 7, 25, 100}) {
                List<Long> byOffset = new ArrayList<>();
                long offsetTotal = -1;
                for (int page = 0; ; page++) {
                    ProductPage result = strategy.search(query, page, size);
                    offsetTotal = result.totalElements();
                    if (result.items().isEmpty()) break;
                    result.items().forEach(product -> byOffset.add(product.id()));
                }

                List<Long> byKeyset = new ArrayList<>();
                long afterId = Long.MAX_VALUE;
                long keysetTotal = -1;
                while (true) {
                    ProductPage result = strategy.searchAfter(query, afterId, size);
                    keysetTotal = result.totalElements();
                    assertThat(result.page()).isZero();
                    if (result.items().isEmpty()) break;
                    result.items().forEach(product -> byKeyset.add(product.id()));
                    afterId = result.items().getLast().id();
                }

                String label = "query='" + query + "' size=" + size;
                assertThat(byKeyset).as(label).isEqualTo(byOffset);
                assertThat(keysetTotal).as(label).isEqualTo(offsetTotal);
                assertThat(byKeyset).as(label).isSortedAccordingTo(java.util.Comparator.reverseOrder());
            }
        }
    }

    @Test
    void keysetNeverReturnsInactiveProductsAndRespectsTheCursor() {
        ProductPage all = strategy.searchAfter("laptop", Long.MAX_VALUE, 100);

        assertThat(all.totalElements()).isEqualTo(12);
        assertThat(all.items()).allSatisfy(product -> assertThat(product.status()).isEqualTo(ProductStatus.ACTIVE));
        long cursor = all.items().get(4).id();
        ProductPage next = strategy.searchAfter("laptop", cursor, 100);
        assertThat(next.items()).hasSize(7).allSatisfy(product -> assertThat(product.id()).isLessThan(cursor));
        assertThat(next.totalPages()).isEqualTo(1);
    }

    @Test
    void countCacheKeepsTheTotalForTheTtlThenRefreshes() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        LikeProductSearchStrategy cached = new LikeProductSearchStrategy(jdbc, products,
                new SearchCountCache(Duration.ofSeconds(30), clock, 100));

        assertThat(cached.searchAfter("laptop", Long.MAX_VALUE, 5).totalElements()).isEqualTo(12);
        Product added = products.save(new Product(null, "SRCH-NEW", "Laptop mới", "", new BigDecimal("1000"), 1,
                ProductStatus.ACTIVE, null));

        ProductPage stale = cached.searchAfter("laptop", Long.MAX_VALUE, 5);
        assertThat(stale.items().getFirst().id()).as("danh sách luôn đọc từ database").isEqualTo(added.id());
        assertThat(stale.totalElements()).as("tổng số còn trong TTL").isEqualTo(12);

        clock.advance(Duration.ofSeconds(31));
        assertThat(cached.searchAfter("laptop", Long.MAX_VALUE, 5).totalElements()).isEqualTo(13);
    }

    @Test
    void fulltextStrategyFallsBackToLikeForTermsFulltextCannotIndex() {
        FullTextProductSearchStrategy fulltext = new FullTextProductSearchStrategy(jdbc, strategy,
                new SearchCountCache(Duration.ZERO, Clock.systemUTC(), 10), 3);

        for (String query : new String[]{"sr", "srch-1", "laptop the"}) {
            assertThat(fulltext.search(query, 0, 10)).as(query).isEqualTo(strategy.search(query, 0, 10));
            assertThat(fulltext.searchAfter(query, Long.MAX_VALUE, 10)).as(query)
                    .isEqualTo(strategy.searchAfter(query, Long.MAX_VALUE, 10));
        }
        assertThat(fulltext.search("sr", 0, 10).totalElements()).isEqualTo(25);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) { this.now = now; }

        void advance(Duration duration) { now = now.plus(duration); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return now; }
    }
}