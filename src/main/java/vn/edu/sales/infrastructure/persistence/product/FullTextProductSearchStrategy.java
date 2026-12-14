package vn.edu.sales.infrastructure.persistence.product;

import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductSearchStrategy;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The {@code fulltext} mode uses {@code MATCH(name, description) AGAINST (? IN BOOLEAN MODE)} on the
 * FULLTEXT index created by migration V6. It only runs on MySQL (H2 does not support MATCH ... AGAINST).
 */
public class FullTextProductSearchStrategy implements ProductSearchStrategy {
    private static final String LIST_ALL = "p.status = 'ACTIVE'";
    private static final String MATCH = LIST_ALL
            + " AND MATCH(p.name, p.description) AGAINST (? IN BOOLEAN MODE)";
    private static final String SELECT = "SELECT " + ProductRows.COLUMNS + " FROM products p WHERE ";

    private final JdbcTemplate jdbc;
    private final ProductSearchStrategy fallback;
    private final SearchCountCache counts;
    private final int minTokenSize;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public FullTextProductSearchStrategy(JdbcTemplate jdbc, ProductSearchStrategy fallback,
                                         SearchCountCache counts, int minTokenSize) {
        this(jdbc, fallback, counts, minTokenSize, DatabaseCircuitBreakerGuard.noop());
    }

    public FullTextProductSearchStrategy(JdbcTemplate jdbc, ProductSearchStrategy fallback,
                                         SearchCountCache counts, int minTokenSize,
                                         DatabaseCircuitBreakerGuard dbGuard) {
        this.jdbc = jdbc;
        this.fallback = fallback;
        this.counts = counts;
        this.minTokenSize = minTokenSize;
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public ProductPage search(String query, int page, int size) {
        Optional<Filter> filter = filter(query);
        if (filter.isEmpty()) return fallback.search(query, page, size);
        Filter f = filter.get();
        return dbGuard.execute(() -> {
            List<Product> items = jdbc.query(SELECT + f.where() + " ORDER BY p.id DESC LIMIT ? OFFSET ?",
                    ProductRows.MAPPER, with(f.args(), size, (long) page * size));
            return page(items, page, size, total(f));
        });
    }

    @Override
    public ProductPage searchAfter(String query, long afterId, int size) {
        Optional<Filter> filter = filter(query);
        if (filter.isEmpty()) return fallback.searchAfter(query, afterId, size);
        Filter f = filter.get();
        return dbGuard.execute(() -> {
            List<Product> items = jdbc.query(SELECT + f.where() + " AND p.id < ? ORDER BY p.id DESC LIMIT ?",
                    ProductRows.MAPPER, with(f.args(), afterId, size));
            return page(items, 0, size, total(f));
        });
    }

    private Optional<Filter> filter(String query) {
        if (query.isEmpty()) return Optional.of(new Filter(LIST_ALL, new Object[0], "all"));
        return FullTextQuery.toBooleanMode(query, minTokenSize)
                .map(boolQuery -> new Filter(MATCH, new Object[]{boolQuery}, "ft:" + boolQuery));
    }

    private long total(Filter filter) {
        return counts.get(filter.cacheKey(), () -> {
            Long total = jdbc.queryForObject("SELECT COUNT(*) FROM products p WHERE " + filter.where(),
                    Long.class, filter.args());
            return total == null ? 0 : total;
        });
    }

    private static ProductPage page(List<Product> items, int page, int size, long total) {
        return new ProductPage(items, page, size, total, ProductRows.totalPages(total, size));
    }

    private static Object[] with(Object[] args, Object... extra) {
        Object[] all = Arrays.copyOf(args, args.length + extra.length);
        System.arraycopy(extra, 0, all, args.length, extra.length);
        return all;
    }

    private record Filter(String where, Object[] args, String cacheKey) {
    }
}