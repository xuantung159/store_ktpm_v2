package vn.edu.sales.infrastructure.persistence.product;

/**
 * PRODUCT_SEARCH_MODE flag for Task 3.3 (E8).
 */
public enum ProductSearchMode {
    LIKE,
    FULLTEXT;

    /** Accepts only these two values (case-insensitive); any other value prevents the application from starting. */
    public static ProductSearchMode parse(String value) {
        if ("like".equalsIgnoreCase(value)) return LIKE;
        if ("fulltext".equalsIgnoreCase(value)) return FULLTEXT;
        throw new IllegalStateException(
                "app.search.products.mode phải là 'like' hoặc 'fulltext', nhận được: " + value);
    }
}