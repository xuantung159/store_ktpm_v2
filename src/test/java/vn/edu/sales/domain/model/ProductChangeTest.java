package vn.edu.sales.domain.model;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class ProductChangeTest {
    private final Product base = new Product(1L, "SKU-1", "Chuột", "Mô tả", new BigDecimal("100000"), 5,
            ProductStatus.ACTIVE, 0L);

    @Test
    void newProductIsACatalogChange() {
        assertThat(ProductChange.between(null, base)).isEqualTo(ProductChange.CATALOG);
    }

    @Test
    void identicalProductIsNone() {
        assertThat(ProductChange.between(base, base)).isEqualTo(ProductChange.NONE);
    }

    @Test
    void versionAloneIsNotAChange() {
        Product newerVersion = new Product(1L, "SKU-1", "Chuột", "Mô tả", new BigDecimal("100000"), 5,
                ProductStatus.ACTIVE, 9L);
        assertThat(ProductChange.between(base, newerVersion)).isEqualTo(ProductChange.NONE);
    }

    @Test
    void sellingWithoutSellingOutOnlyChangesStockQuantity() {
        ProductChange change = ProductChange.between(base, base.withStock(3));
        assertThat(change).isEqualTo(ProductChange.STOCK_QUANTITY);
        assertThat(change.invalidatesList()).isFalse();
    }

    @Test
    void restockingWithoutCrossingZeroOnlyChangesStockQuantity() {
        assertThat(ProductChange.between(base, base.withStock(50))).isEqualTo(ProductChange.STOCK_QUANTITY);
    }

    @Test
    void sellingTheLastUnitsCrossesTheSoldOutBoundary() {
        ProductChange change = ProductChange.between(base, base.withStock(0));
        assertThat(change).isEqualTo(ProductChange.AVAILABILITY);
        assertThat(change.invalidatesList()).isTrue();
    }

    @Test
    void restockingFromZeroCrossesTheSoldOutBoundary() {
        assertThat(ProductChange.between(base.withStock(0), base.withStock(4))).isEqualTo(ProductChange.AVAILABILITY);
    }

    @Test
    void stayingSoldOutIsNone() {
        assertThat(ProductChange.between(base.withStock(0), base.withStock(0))).isEqualTo(ProductChange.NONE);
    }

    @Test
    void priceNameDescriptionSkuAndStatusAreCatalogChanges() {
        assertThat(ProductChange.between(base, withPrice(base, "120000"))).isEqualTo(ProductChange.CATALOG);
        assertThat(ProductChange.between(base, new Product(1L, "SKU-1", "Chuột mới", "Mô tả",
                base.price(), 5, ProductStatus.ACTIVE, 0L))).isEqualTo(ProductChange.CATALOG);
        assertThat(ProductChange.between(base, new Product(1L, "SKU-1", "Chuột", "Mô tả khác",
                base.price(), 5, ProductStatus.ACTIVE, 0L))).isEqualTo(ProductChange.CATALOG);
        assertThat(ProductChange.between(base, new Product(1L, "SKU-2", "Chuột", "Mô tả",
                base.price(), 5, ProductStatus.ACTIVE, 0L))).isEqualTo(ProductChange.CATALOG);
        assertThat(ProductChange.between(base, base.inactive())).isEqualTo(ProductChange.CATALOG);
        assertThat(ProductChange.CATALOG.invalidatesList()).isTrue();
    }

    @Test
    void samePriceWithDifferentScaleIsNotACatalogChange() {
        assertThat(ProductChange.between(base, withPrice(base, "100000.00"))).isEqualTo(ProductChange.NONE);
    }

    @Test
    void catalogChangeWinsOverStockChangeInTheSameWrite() {
        Product both = new Product(1L, "SKU-1", "Chuột", "Mô tả", new BigDecimal("90000"), 3,
                ProductStatus.ACTIVE, 0L);
        assertThat(ProductChange.between(base, both)).isEqualTo(ProductChange.CATALOG);
    }

    @Test
    void ofStockMatchesTheSoldOutBoundary() {
        assertThat(ProductChange.ofStock(5, 5)).isEqualTo(ProductChange.NONE);
        assertThat(ProductChange.ofStock(5, 1)).isEqualTo(ProductChange.STOCK_QUANTITY);
        assertThat(ProductChange.ofStock(5, 0)).isEqualTo(ProductChange.AVAILABILITY);
        assertThat(ProductChange.ofStock(0, 1)).isEqualTo(ProductChange.AVAILABILITY);
    }

    @Test
    void strongestKeepsTheMoreSevereChange() {
        assertThat(ProductChange.NONE.strongest(ProductChange.STOCK_QUANTITY)).isEqualTo(ProductChange.STOCK_QUANTITY);
        assertThat(ProductChange.CATALOG.strongest(ProductChange.AVAILABILITY)).isEqualTo(ProductChange.CATALOG);
        assertThat(ProductChange.AVAILABILITY.strongest(ProductChange.STOCK_QUANTITY)).isEqualTo(ProductChange.AVAILABILITY);
        assertThat(ProductChange.STOCK_QUANTITY.strongest(null)).isEqualTo(ProductChange.STOCK_QUANTITY);
    }

    private static Product withPrice(Product product, String price) {
        return new Product(product.id(), product.sku(), product.name(), product.description(),
                new BigDecimal(price), product.stockQuantity(), product.status(), product.version());
    }
}