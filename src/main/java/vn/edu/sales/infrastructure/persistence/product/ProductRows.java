package vn.edu.sales.infrastructure.persistence.product;

import org.springframework.jdbc.core.RowMapper;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;

/** Shared component of JDBC-based search strategies. */
final class ProductRows {
    static final String COLUMNS = "p.id, p.sku, p.name, p.description, p.price, p.stock_quantity, p.status, p.version";

    static final RowMapper<Product> MAPPER = (rs, row) -> new Product(
            rs.getLong("id"), rs.getString("sku"), rs.getString("name"), rs.getString("description"),
            rs.getBigDecimal("price"), rs.getInt("stock_quantity"),
            ProductStatus.valueOf(rs.getString("status")), rs.getLong("version"));

    private ProductRows() {
    }

    /** Same formula as Spring Data Page: zero elements means zero pages. */
    static int totalPages(long totalElements, int size) {
        return (int) ((totalElements + size - 1) / size);
    }
}