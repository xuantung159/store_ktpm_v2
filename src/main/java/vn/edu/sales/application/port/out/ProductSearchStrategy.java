package vn.edu.sales.application.port.out;

/**
 * Public search strategy for ACTIVE products (Task 3.3, PRODUCT_SEARCH_MODE flag).
 * All search methods sort by descending ID so both pagination types use the same order.
 *
 * <p>{@code query} has been trimmed, is non-null, and is at most 100 characters; empty means list all.
 */
public interface ProductSearchStrategy {

    ProductPage search(String query, int page, int size);

    ProductPage searchAfter(String query, long afterId, int size);
}