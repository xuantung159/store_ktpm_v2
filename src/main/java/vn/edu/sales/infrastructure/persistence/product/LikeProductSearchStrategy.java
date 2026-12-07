package vn.edu.sales.infrastructure.persistence.product;

import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.ProductSearchStrategy;
import vn.edu.sales.domain.model.Product;

import java.util.List;

public class LikeProductSearchStrategy implements ProductSearchStrategy {
    private static final String TEXT_FILTER =
            "(? = '' OR LOWER(p.name) LIKE LOWER(?) OR LOWER(p.sku) LIKE LOWER(?))";
    private static final String AFTER_SQL = "SELECT " + ProductRows.COLUMNS + " FROM products p "
            + "WHERE p.status = 'ACTIVE' AND p.id < ? AND " + TEXT_FILTER + " ORDER BY p.id DESC LIMIT ?";
    private static final String COUNT_SQL = "SELECT COUNT(*) FROM products p "
            + "WHERE p.status = 'ACTIVE' AND " + TEXT_FILTER;

    private final JdbcTemplate jdbc;
    private final ProductRepository products;
    private final SearchCountCache counts;

    public LikeProductSearchStrategy(JdbcTemplate jdbc, ProductRepository products, SearchCountCache counts) {
        this.jdbc = jdbc;
        this.products = products;
        this.counts = counts;
    }

    @Override
    public ProductPage search(String query, int page, int size) {
        return products.searchActive(query, page, size);
    }

    @Override
    public ProductPage searchAfter(String query, long afterId, int size) {
        String pattern = "%" + query + "%";
        List<Product> items = jdbc.query(AFTER_SQL, ProductRows.MAPPER, afterId, query, pattern, pattern, size);
        long total = counts.get("like:" + query, () -> count(query, pattern));
        return new ProductPage(items, 0, size, total, ProductRows.totalPages(total, size));
    }

    private long count(String query, String pattern) {
        Long total = jdbc.queryForObject(COUNT_SQL, Long.class, query, pattern, pattern);
        return total == null ? 0 : total;
    }
}