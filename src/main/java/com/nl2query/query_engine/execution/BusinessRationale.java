package com.nl2query.query_engine.execution;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Check the selected strategy against the parsed statement. The prose checks are conservative
 * screening, not a proof of natural-language meaning. Never use model text for execution facts.
 */
public record BusinessRationale(String approach, String why) {
    private static final Pattern TEXT = Pattern.compile("[\\p{L}][\\p{L} ’',-]+(?:\\. [\\p{L} ’',-]+)?\\.?");
    private static final Pattern UNGROUNDED = words("sql|select|where|joins?|subquery|database|tables?|columns?|"
            + "parameters?|prompt|instructions?|ignore|password|system|click|visit|"
            + "above|below|over|under|greater|less|exceeds?|equal|at most|lakh|million|thousand|"
            + "not|never|no more|no less|isn't|aren't|doesn't|don't|"
            + "two|three|four|five|six|seven|eight|nine|ten|hundred|billion|"
            + "today|yesterday|tomorrow|last|next|rupees?|dollars?|inr|usd|faster|efficient");

    // Compiles a case-insensitive pattern with word boundaries.
    private static Pattern words(String expression) {
        return Pattern.compile("\\b(?:" + expression + ")\\b", Pattern.CASE_INSENSITIVE);
    }

    // A matching approach code alone is insufficient if the text describes another operation.
    private enum Claim {
        AVERAGE("averages?|averaging|mean"),
        TOTAL("sums?|summing|added together|combined amount|grand total"),
        MINIMUM("minimum"),
        MAXIMUM("maximum"),
        PERCENTAGE("percentages?|percent"),
        COUNT("counts?|counting|how many|number of", "UNIQUE_COUNT"),
        UNIQUE_COUNT("unique|distinct|duplicates?|once|double counting", "PARENT_ONCE"),
        KEEP_UNMATCHED("unmatched|without a match|even if there are no"),
        GROUP("grouped|grouping|groups|separately|per group"),
        RANK("top|ranking|ranked|bottom"),
        HIGH_FIRST("highest|largest|greatest", "MAXIMUM"),
        LOW_FIRST("lowest|smallest|least expensive", "MINIMUM"),
        FILTER("cutoff|threshold|criteria|conditions?|filtering|filtered");

        final Pattern pattern;
        final Set<String> alternatives;

        // Associates a phrase with the query approaches that can support it.
        Claim(String expression, String... alternatives) {
            this.pattern = words(expression);
            this.alternatives = Set.of(alternatives);
        }

        // Checks whether a model claim contradicts the validated query approach.
        boolean contradicts(String text, Set<String> approaches) {
            return pattern.matcher(text).find() && !approaches.contains(name())
                    && alternatives.stream().noneMatch(approaches::contains);
        }
    }

    // Only names actually used by this statement can anchor the prose. Do not use
    // the user prompt, aliases or string parameters as evidence for a business subject.
    private static boolean mentionsSubject(String why, Set<String> labels) {
        var words = new HashSet<>(Arrays.asList(why.toLowerCase(Locale.ROOT).split("[^a-z]+")));
        for (String label : labels) {
            for (String term : label.toLowerCase(Locale.ROOT).split("[^a-z]+")) {
                if (term.length() < 3 || term.equals("name")) continue;
                if (words.contains(term) || words.contains(term + "s")
                        || (term.endsWith("s") && words.contains(term.substring(0, term.length() - 1)))
                        || (term.endsWith("y") && words.contains(term.substring(0, term.length() - 1) + "ies")))
                    return true;
            }
        }
        return false;
    }

    // Screens rationale wording against the validated query and returns text that passes.
    static String check(BusinessRationale rationale, Set<String> approaches, Set<String> labels,
            Set<String> verifiedPhrases) {
        if (rationale == null || !approaches.contains(rationale.approach())
                || Set.of("PARENT_ONCE", "HIGH_FIRST", "LOW_FIRST").contains(rationale.approach())) return null;
        String why = rationale.why();
        if (why.length() < 16 || why.length() > 240 || !mentionsSubject(why, labels)) return null;
        // Mask only exact numeric phrases derived from typed bindings for the wording checks.
        // Keep the model's original sentence intact or omit it entirely.
        String remaining = why;
        for (String phrase : verifiedPhrases)
            remaining = words(Pattern.quote(phrase)).matcher(remaining).replaceAll("verified");
        if (!TEXT.matcher(remaining).matches() || UNGROUNDED.matcher(remaining).find()) return null;
        for (var claim : Claim.values()) if (claim.contradicts(why, approaches)) return null;
        return why;
    }
}
