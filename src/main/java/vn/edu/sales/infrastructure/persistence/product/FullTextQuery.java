package vn.edu.sales.infrastructure.persistence.product;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Converts a user keyword into a MySQL-safe BOOLEAN MODE string, or indicates that FULLTEXT
 * cannot be used so the strategy can fall back to LIKE.
 * If any word falls into either of these categories, the result is {@link Optional#empty()} and the
 * caller uses LIKE, so results still match the user's intent instead of silently returning nothing.
 *
 * <p>Only letters and digits (from any script) are retained, so user-entered operators
 * {@code + - < > ( ) ~ * " @} cannot make it into the BOOLEAN MODE string.
 */
public final class FullTextQuery {
    /** Limits overly long queries; extra terms are dropped (the result is a superset of the intended set, not empty). */
    static final int MAX_TERMS = 8;

    /** InnoDB's default list (INFORMATION_SCHEMA.INNODB_FT_DEFAULT_STOPWORD). */
    private static final Set<String> STOPWORDS = Set.of(
            "a", "about", "an", "are", "as", "at", "be", "by", "com", "de", "en", "for", "from", "how",
            "i", "in", "is", "it", "la", "of", "on", "or", "that", "the", "this", "to", "was", "what",
            "when", "where", "who", "will", "with", "und", "www");

    private static final Pattern NOT_LETTER_OR_DIGIT = Pattern.compile("[^\\p{L}\\p{N}]+");

    private FullTextQuery() {
    }

    /**
     * @return a string like {@code +laptop* +dell*} (all terms required, prefix matching), or empty
     *         if there are no terms or FULLTEXT cannot process a term.
     */
    public static Optional<String> toBooleanMode(String raw, int minTokenSize) {
        if (raw == null) return Optional.empty();
        String text = Normalizer.normalize(raw, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        List<String> terms = new ArrayList<>();
        for (String token : NOT_LETTER_OR_DIGIT.split(text)) {
            if (token.isEmpty()) continue;
            if (token.codePointCount(0, token.length()) < minTokenSize || STOPWORDS.contains(token)) {
                return Optional.empty();
            }
            terms.add("+" + token + "*");
            if (terms.size() == MAX_TERMS) break;
        }
        return terms.isEmpty() ? Optional.empty() : Optional.of(String.join(" ", terms));
    }
}