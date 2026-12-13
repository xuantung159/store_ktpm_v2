package vn.edu.sales.infrastructure.cache;

import java.util.Locale;

/**
 * Flag distinguishing two product-list cache invalidation strategies, for measuring E4 (current) and E4b (fixed).
 */
public enum CacheInvalidationMode {
    /** Phase 1: every product write (including stock deductions for orders) invalidates the entire list cache. */
    FULL,
    /** Fixed: invalidate the list only when the catalog changes or stock crosses the out-of-stock threshold. */
    SELECTIVE;

    public static CacheInvalidationMode parse(String value) {
        if (value == null || value.isBlank()) return FULL;
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "app.cache.products.invalidation-mode phải là 'full' hoặc 'selective', nhận được: " + value,
                    exception);
        }
    }
}