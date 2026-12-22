package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.ApiException;

import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.JdbcNamedParameter;
import net.sf.jsqlparser.schema.Column;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/** A conservative equivalence check. Unrecognized wording stays on the generation path. */
public final class SemanticQueryMatcher {
    // Keeps literal matching and rebinding operations static.
    private SemanticQueryMatcher() {}

    // Shared by PostgreSQL candidate selection and the exact Java wording check.
    public static final String LITERAL_PATTERN =
            "(?<![a-zA-Z0-9_])(?:'[^']+'|\"[^\"]+\"|[0-9]{4}-[0-9]{2}-[0-9]{2}|-?[0-9]+(?:[.][0-9]+)?)(?![a-zA-Z0-9_])";
    private static final Pattern LITERALS = Pattern.compile(LITERAL_PATTERN);

    // Checks whether the question contains a recognized literal.
    public static boolean hasLiteral(String question) {
        return LITERALS.matcher(question).find();
    }

    private static final Pattern FILTER = Pattern.compile(
            "([a-z_ ]+) (more than|greater than|above|>|less than|below|<|at least|>=|at most|<=|equal to|=)"
                    + " ([0-9]+(?:\\.[0-9]+)?)(?: ([a-z]+))?");

    // Attempts to rebind using literal values without unit conversions.
    public static Optional<ParameterizedQuery> rebind(
            String approved, String incoming, SqlValidator.ValidatedQuery validated) {
        return rebind(approved, incoming, validated, (column, unit) -> Optional.empty());
    }

    @FunctionalInterface
    public interface UnitLookup {
        // Returns an approved conversion multiplier for a column and unit.
        Optional<BigDecimal> multiplier(String column, String unit);
    }

    // Attempts to reuse a validated template with bindings from the incoming question.
    public static Optional<ParameterizedQuery> rebind(
            String approved, String incoming, SqlValidator.ValidatedQuery validated, UnitLookup units) {
        if (validated.staged()) return Optional.empty();
        var query = validated.query();
        String original = normalize(approved);
        String current = normalize(incoming);
        if (query.values().isEmpty())
            return original.equals(current) ? Optional.of(query) : Optional.empty();

        // For unchanged wording, align explicit literals one-to-one with the approved bindings.
        // Keep the existing operator check for simple numeric filter paraphrases.
        if (!FILTER.matcher(original).matches()) {
            return replaceLiterals(approved, incoming, query);
        }

        return rebindNumericFilter(original, current, query, validated, units);
    }

    // Rebinds a single numeric filter after checking its meaning against the approved SQL.
    private static Optional<ParameterizedQuery> rebindNumericFilter(
            String original, String current, ParameterizedQuery query,
            SqlValidator.ValidatedQuery validated, UnitLookup units) {
        // The single number must account for the entire binding map and be the actual
        // WHERE comparison. Never copy a saved value for another filter, limit or date.
        var having = validated.select.getHaving();
        var predicate = having == null ? validated.select.getWhere() : having;
        if (query.values().size() != 1
                || !(predicate instanceof BinaryExpression comparison)
                || (having == null && !(comparison.getLeftExpression() instanceof Column))
                || !(comparison.getRightExpression() instanceof JdbcNamedParameter parameter)
                || !(query.values().get(parameter.getName()) instanceof Number prior))
            return Optional.empty();

        var before = FILTER.matcher(original);
        var after = FILTER.matcher(current);
        if (!before.matches() || !after.matches() || !before.group(1).equals(after.group(1))
                || !operator(before.group(2)).equals(comparison.getStringExpression())
                || !operator(after.group(2)).equals(comparison.getStringExpression()))
            return Optional.empty();

        String column = validated.resolved.get(comparison.getLeftExpression());
        var previous = value(before, column, units);
        if (previous.isEmpty() || previous.get().compareTo(new BigDecimal(prior.toString())) != 0)
            return Optional.empty();
        return value(after, column, units).map(amount -> new ParameterizedQuery(
                query.sql(), Map.of(parameter.getName(), amount), query.types()));
    }

    // Aligns incoming literals with the saved bindings when the wording matches.
    private static Optional<ParameterizedQuery> replaceLiterals(String original, String incoming,
            ParameterizedQuery query) {
        var before = LITERALS.matcher(original);
        var after = LITERALS.matcher(incoming);
        var values = new HashMap<String, Object>();
        int left = 0, right = 0;
        while (before.find()) {
            if (!after.find() || !original.substring(left, before.start()).equals(incoming.substring(right, after.start())))
                return Optional.empty();
            if (!replaceLiteral(before.group(), after.group(), query, values)) return Optional.empty();
            left = before.end();
            right = after.end();
        }
        if (after.find() || !original.substring(left).equals(incoming.substring(right))
                || !values.keySet().equals(query.values().keySet())) return Optional.empty();
        try {
            return Optional.of(new ParameterizedQuery(query.sql(), values, query.types()));
        } catch (ApiException invalidType) {
            return Optional.empty();
        }
    }

    // Replaces one unambiguous binding or verifies that an unbound literal stayed the same.
    private static boolean replaceLiteral(String oldLiteral, String newLiteral,
            ParameterizedQuery query, Map<String, Object> values) {
        String matched = null;
        for (var entry : query.values().entrySet()) {
            if (!matchesValue(oldLiteral, entry.getValue(), query.types().get(entry.getKey()))) continue;
            if (matched != null || values.containsKey(entry.getKey())) return false;
            matched = entry.getKey();
        }
        if (matched == null) {
            if (!oldLiteral.equals(newLiteral)) return false;
        } else {
            var replacement = literalValue(newLiteral, query.types().get(matched));
            if (replacement == null) return false;
            values.put(matched, replacement);
        }
        return true;
    }

    // Checks whether a question literal represents a saved parameter value.
    private static boolean matchesValue(String literal, Object value, String type) {
        var parsed = literalValue(literal, type);
        if (parsed instanceof BigDecimal n && value instanceof Number)
            return n.compareTo(new BigDecimal(value.toString())) == 0;
        return parsed != null && parsed.toString().equals(value.toString());
    }

    // Parses a numeric, quoted, or date literal for a declared parameter type.
    private static Object literalValue(String literal, String type) {
        if (Set.of("NUMERIC", "INTEGER", "BIGINT").contains(type)) {
            try {
                return new BigDecimal(literal);
            } catch (NumberFormatException invalidNumber) {
                return null;
            }
        }
        if (literal.startsWith("'") || literal.startsWith("\"")) {
            return literal.substring(1, literal.length() - 1);
        }
        return type.equals("DATE") ? literal : null;
    }

    // Normalizes common question phrasing for the numeric filter comparison.
    private static String normalize(String text) {
        return text.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")
                .replaceFirst("[?]$", "")
                .replaceFirst("^(show me|show|list|select|find) ", "list ")
                .replaceFirst("^how many ", "count ");
    }

    // Maps comparison phrases to their SQL operators.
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

    // Reads a numeric filter amount and applies an approved unit conversion.
    private static Optional<BigDecimal> value(java.util.regex.Matcher match, String column, UnitLookup units) {
        var amount = new BigDecimal(match.group(3));
        if (match.group(4) == null) return Optional.of(amount);
        if (column == null) return Optional.empty();
        return units.multiplier(column, match.group(4)).map(amount::multiply);
    }
}
