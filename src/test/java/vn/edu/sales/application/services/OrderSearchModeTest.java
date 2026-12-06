package vn.edu.sales.application.services;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderSearchModeTest {
    @Test
    void acceptsTheTwoDocumentedValuesIgnoringCase() {
        assertThat(OrderSearchMode.parse("n_plus_one")).isEqualTo(OrderSearchMode.N_PLUS_ONE);
        assertThat(OrderSearchMode.parse("N_PLUS_ONE")).isEqualTo(OrderSearchMode.N_PLUS_ONE);
        assertThat(OrderSearchMode.parse("batch")).isEqualTo(OrderSearchMode.BATCH);
        assertThat(OrderSearchMode.parse("Batch")).isEqualTo(OrderSearchMode.BATCH);
    }

    @Test
    void rejectsAnythingElseInsteadOfSilentlyFallingBack() {
        for (String invalid : new String[]{null, "", "  ", "n-plus-one", "fast"}) {
            assertThatThrownBy(() -> OrderSearchMode.parse(invalid))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("app.order.search-mode");
        }
    }
}