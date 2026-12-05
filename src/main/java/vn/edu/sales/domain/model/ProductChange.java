package vn.edu.sales.domain.model;

import java.util.Objects;

/**
 * <p>Catalog data (SKU, name, description, price, status) changes infrequently and appears on every list page.
 * Stock quantity changes with each order. Treating these two types alike would invalidate the entire list cache
 * for every order (Task 3.1, E4). This classification allows list caches to be invalidated only when
 * a list viewer would actually see a difference.
 *
 * <p>The declaration order represents increasing strength; see {@link #strongest(ProductChange)}.
 */
public enum ProductChange {
    /** No difference (the same data was written again). */
    NONE,
    /** Only the stock quantity changed, remaining on the same side of the sold-out threshold (e.g. 5 → 3). */
    STOCK_QUANTITY,
    /** Stock crossed the sold-out threshold: &gt;0 → 0 or 0 → &gt;0. */
    AVAILABILITY,
    /** Catalog data changed, or a new product was created. */
    CATALOG;

    /** Lists and search results only need invalidation when catalog data changes or stock crosses the sold-out threshold. */
    public boolean invalidatesList() {
        return this == CATALOG || this == AVAILABILITY;
    }

    /**
     * Classifies a stock-only change. Used by flows that know only the stock before and after
     * (e.g. an atomic UPDATE or an expired-reservation stock restoration job) and do not have a full Product object.
     */
    public static ProductChange ofStock(int stockBefore, int stockAfter) {
        if (stockBefore == stockAfter) return NONE;
        boolean soldOutBefore = stockBefore <= 0;
        boolean soldOutAfter = stockAfter <= 0;
        return soldOutBefore != soldOutAfter ? AVAILABILITY : STOCK_QUANTITY;
    }

    public static ProductChange between(Product before, Product after) {
        Objects.requireNonNull(after, "after");
        if (before == null || catalogDiffers(before, after)) return CATALOG;
        return ofStock(before.stockQuantity(), after.stockQuantity());
    }

    /** Selects the stronger type when a product appears multiple times in the same write. */
    public ProductChange strongest(ProductChange other) {
        return other == null || ordinal() >= other.ordinal() ? this : other;
    }

    private static boolean catalogDiffers(Product before, Product after) {
        return !Objects.equals(before.sku(), after.sku())
                || !Objects.equals(before.name(), after.name())
                || !Objects.equals(before.description(), after.description())
                // compareTo: 100 and 100.00 represent the same price, not a catalog change.
                || before.price().compareTo(after.price()) != 0
                || before.status() != after.status();
    }
}