package vn.edu.sales.infrastructure.persistence.product;

import org.junit.jupiter.api.Test;

import java.text.Normalizer;

import static org.assertj.core.api.Assertions.assertThat;

class FullTextQueryTest {
    @Test
    void everyTermIsRequiredAndMatchesAsPrefix() {
        assertThat(FullTextQuery.toBooleanMode("laptop dell", 3)).contains("+laptop* +dell*");
        assertThat(FullTextQuery.toBooleanMode("  Laptop   DELL  ", 3)).contains("+laptop* +dell*");
    }

    @Test
    void booleanOperatorsTypedByTheUserCannotReachTheQuery() {
        assertThat(FullTextQuery.toBooleanMode("+laptop -dell ~asus <sony> (razer) \"corsair\" @kingston*", 3))
                .contains("+laptop* +dell* +asus* +sony* +razer* +corsair* +kingston*");
        assertThat(FullTextQuery.toBooleanMode("laptop' OR 1=1 --", 3)).isEmpty(); // 'or' và '1' quá ngắn: quay về LIKE
        assertThat(FullTextQuery.toBooleanMode("laptop*; DROP TABLE products", 3))
                .contains("+laptop* +drop* +table* +products*");
    }

    @Test
    void vietnameseWordsKeepTheirDiacriticsInTheirPrecomposedForm() {
        assertThat(FullTextQuery.toBooleanMode("Bàn phím cơ", 3)).isEmpty(); // 'cơ' chỉ 2 ký tự
        assertThat(FullTextQuery.toBooleanMode("Bàn phím", 3)).contains("+bàn* +phím*");
        String decomposed = Normalizer.normalize("bàn phím", Normalizer.Form.NFD);
        assertThat(FullTextQuery.toBooleanMode(decomposed, 3)).contains("+bàn* +phím*");
    }

    @Test
    void anyTermTooShortForTheIndexMeansFallbackToLike() {
        assertThat(FullTextQuery.toBooleanMode("ổ", 3)).isEmpty();
        assertThat(FullTextQuery.toBooleanMode("tv samsung", 3)).isEmpty();
        assertThat(FullTextQuery.toBooleanMode("KB-001", 3)).isEmpty();
        assertThat(FullTextQuery.toBooleanMode("tv samsung", 2)).contains("+tv* +samsung*");
    }

    @Test
    void innoDbStopwordsMeanFallbackToLike() {
        assertThat(FullTextQuery.toBooleanMode("the laptop", 3)).isEmpty();
        assertThat(FullTextQuery.toBooleanMode("laptop for gaming", 3)).isEmpty();
    }

    @Test
    void blankOrSymbolOnlyInputHasNoUsableTerm() {
        assertThat(FullTextQuery.toBooleanMode(null, 3)).isEmpty();
        assertThat(FullTextQuery.toBooleanMode("", 3)).isEmpty();
        assertThat(FullTextQuery.toBooleanMode("  ", 3)).isEmpty();
        assertThat(FullTextQuery.toBooleanMode("+-*()", 3)).isEmpty();
    }

    @Test
    void veryLongInputIsCappedAtTheMaximumNumberOfTerms() {
        String many = "alpha bravo charlie delta echo foxtrot golf hotel india juliet";
        String result = FullTextQuery.toBooleanMode(many, 3).orElseThrow();
        assertThat(result.split(" ")).hasSize(FullTextQuery.MAX_TERMS);
        assertThat(result).startsWith("+alpha* +bravo*").doesNotContain("india");
    }
}