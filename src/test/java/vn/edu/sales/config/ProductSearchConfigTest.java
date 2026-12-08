package vn.edu.sales.config;

import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.ProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.product.FullTextProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.product.LikeProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.product.ProductSearchMode;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductSearchConfigTest {
    private static final String H2 = "jdbc:h2:mem:x;MODE=MySQL";
    private static final String MYSQL = "jdbc:mysql://localhost:3309/single_store_team";

    @Test
    void modeAcceptsOnlyTheTwoDocumentedValuesIgnoringCase() {
        assertThat(ProductSearchMode.parse("like")).isEqualTo(ProductSearchMode.LIKE);
        assertThat(ProductSearchMode.parse("LIKE")).isEqualTo(ProductSearchMode.LIKE);
        assertThat(ProductSearchMode.parse("fulltext")).isEqualTo(ProductSearchMode.FULLTEXT);
        assertThat(ProductSearchMode.parse("FullText")).isEqualTo(ProductSearchMode.FULLTEXT);
        for (String invalid : new String[]{null, "", " ", "full-text", "regex"}) {
            assertThatThrownBy(() -> ProductSearchMode.parse(invalid))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("app.search.products.mode");
        }
    }

    @Test
    void likeModeIsTheDefaultAndRunsOnAnyDatabase() {
        ProductSearchStrategy strategy = create(ProductSearchMode.LIKE, Duration.ZERO, 3, H2);
        assertThat(strategy).isInstanceOf(LikeProductSearchStrategy.class);
    }

    @Test
    void fulltextModeOnMysqlWrapsTheLikeStrategyAsFallback() {
        ProductSearchStrategy strategy = create(ProductSearchMode.FULLTEXT, Duration.ofSeconds(30), 3, MYSQL);
        assertThat(strategy).isInstanceOf(FullTextProductSearchStrategy.class);
    }

    @Test
    void fulltextModeOnH2FailsAtStartupInsteadOfAtTheFirstRequest() {
        assertThatThrownBy(() -> create(ProductSearchMode.FULLTEXT, Duration.ZERO, 3, H2))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("MySQL");
        assertThatThrownBy(() -> create(ProductSearchMode.FULLTEXT, Duration.ZERO, 3, null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void invalidTuningValuesAreRejected() {
        assertThatThrownBy(() -> create(ProductSearchMode.LIKE, Duration.ofSeconds(-1), 3, H2))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("count-cache-ttl");
        assertThatThrownBy(() -> create(ProductSearchMode.LIKE, null, 3, H2))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> create(ProductSearchMode.FULLTEXT, Duration.ZERO, 0, MYSQL))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("fulltext-min-token-size");
    }

    private static ProductSearchStrategy create(ProductSearchMode mode, Duration ttl, int minToken, String url) {
        return ProductSearchConfig.create(null, null, mode, ttl, minToken, url, Clock.systemUTC());
    }
}