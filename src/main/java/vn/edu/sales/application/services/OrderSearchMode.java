package vn.edu.sales.application.services;

/**
 * Flag for ORDER_SEARCH_MODE of Task 3.2 (E5): the way to retrieve an order list page.
 */
public enum OrderSearchMode {
    /** Phase 1: retrieve the id list, then call findById for each order, with one query per order (N+1). */
    N_PLUS_ONE,
    /** Fixed: ids match the actual filters, followed by one IN ... JOIN FETCH query for the entire page. */
    BATCH;

    /** Accepts exactly two values (case-insensitive); any other value prevents the application from starting. */
    public static OrderSearchMode parse(String value) {
        if ("n_plus_one".equalsIgnoreCase(value)) return N_PLUS_ONE;
        if ("batch".equalsIgnoreCase(value)) return BATCH;
        throw new IllegalStateException(
                "app.order.search-mode phải là 'n_plus_one' hoặc 'batch', nhận được: " + value);
    }
}