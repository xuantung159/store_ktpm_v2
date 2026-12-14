package vn.edu.sales.infrastructure.inventory;

import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.sales.application.port.out.InventoryDeductionStrategy;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** UPDATE nguyên tử có điều kiện, kiểm tra affectedRows == 1, productId tăng dần. */
public class AtomicInventoryDeductionStrategy implements InventoryDeductionStrategy {
    private static final String DEDUCT = "UPDATE products SET stock_quantity = stock_quantity - ?, "
            + "version = version + 1, updated_at = CURRENT_TIMESTAMP "
            + "WHERE id = ? AND status = 'ACTIVE' AND stock_quantity >= ?";

    private final JdbcTemplate jdbc;
    private final ProductCatalogCache cache;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public AtomicInventoryDeductionStrategy(JdbcTemplate jdbc, ProductCatalogCache cache) {
        this(jdbc, cache, DatabaseCircuitBreakerGuard.noop());
    }

    public AtomicInventoryDeductionStrategy(JdbcTemplate jdbc, ProductCatalogCache cache,
                                            DatabaseCircuitBreakerGuard dbGuard) {
        this.jdbc = jdbc;
        this.cache = cache;
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public List<Product> deduct(Map<Long, Integer> quantities) {
        Map<Long, Integer> sorted = new TreeMap<>(quantities);
        List<Long> ids = new ArrayList<>(sorted.keySet());
        List<Product> before = dbGuard.execute(() -> {
            for (Map.Entry<Long, Integer> entry : sorted.entrySet()) {
                int qty = entry.getValue();
                if (jdbc.update(DEDUCT, qty, entry.getKey(), qty) != 1) throw failure(entry.getKey());
            }
            return load(ids).stream()
                    .map(p -> p.withStock(p.stockQuantity() + sorted.get(p.id()))).toList();
        });
        cache.evictProducts(ids);
        return before;
    }

    private RuntimeException failure(Long id) {
        List<Product> found = load(List.of(id));
        if (found.isEmpty() || found.getFirst().status() != ProductStatus.ACTIVE) {
            return new ResourceNotFoundException("Không tìm thấy sản phẩm: " + id);
        }
        return new BusinessConflictException("Không đủ tồn kho cho sản phẩm: " + found.getFirst().name());
    }

    private List<Product> load(List<Long> ids) {
        String marks = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        return jdbc.query("SELECT id, sku, name, description, price, stock_quantity, status, version "
                + "FROM products WHERE id IN (" + marks + ") ORDER BY id",
                (rs, row) -> new Product(rs.getLong("id"), rs.getString("sku"), rs.getString("name"),
                        rs.getString("description"), rs.getBigDecimal("price"), rs.getInt("stock_quantity"),
                        ProductStatus.valueOf(rs.getString("status")), rs.getLong("version")),
                ids.toArray());
    }
}