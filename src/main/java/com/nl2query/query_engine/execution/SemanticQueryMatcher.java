package com.nl2query.query_engine.execution;

import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.JdbcNamedParameter;
import net.sf.jsqlparser.schema.Column;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** A conservative equivalence check. Unrecognized wording stays on the generation path. */
public final class SemanticQueryMatcher {
    private SemanticQueryMatcher() {}

    private static final Pattern FILTER = Pattern.compile(
            "([a-z_ ]+) (more than|greater than|above|>|less than|below|<|at least|>=|at most|<=|equal to|=)"
                    + " ([0-9]+(?:\\.[0-9]+)?)( lakh| lakhs)?");

    public static Optional<ParameterizedQuery> rebind(
            String approved, String incoming, SqlValidator.ValidatedQuery validated) {
        var query = validated.query();
        String original = normalize(approved);
        String current = normalize(incoming);
        if (query.values().isEmpty())
            return original.equals(current) ? Optional.of(query) : Optional.empty();

        // The single number must account for the entire binding map and be the actual
        // WHERE comparison. Never copy a saved value for another filter, limit or date.
        if (query.values().size() != 1
                || !(validated.select.getWhere() instanceof BinaryExpression comparison)
                || !(comparison.getLeftExpression() instanceof Column)
                || !(comparison.getRightExpression() instanceof JdbcNamedParameter parameter)
                || !(query.values().get(parameter.getName()) instanceof Number prior))
            return Optional.empty();

        var before = FILTER.matcher(original);
        var after = FILTER.matcher(current);
        if (!before.matches() || !after.matches() || !before.group(1).equals(after.group(1))
                || !operator(before.group(2)).equals(comparison.getStringExpression())
                || !operator(after.group(2)).equals(comparison.getStringExpression())
                || value(before).compareTo(new BigDecimal(prior.toString())) != 0)
            return Optional.empty();

        return Optional.of(new ParameterizedQuery(
                query.sql(), Map.of(parameter.getName(), value(after)), query.types()));
    }

    private static String normalize(String text) {
        return text.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")
                .replaceFirst("[?]$", "")
                .replaceFirst("^(show me|show|list|select|find) ", "list ")
                .replaceFirst("^how many ", "count ");
    }

    private static String operator(String words) {
        return switch (words) {
            case "more than", "greater than", "above" -> ">";
            case "less than", "below" -> "<";
            case "at least" -> ">=";
            case "at most" -> "<=";
            case "equal to" -> "=";
            default -> words;
        };
    }

    private static BigDecimal value(java.util.regex.Matcher match) {
        var amount = new BigDecimal(match.group(3));
        return match.group(4) == null ? amount : amount.movePointRight(5);
    }
}
