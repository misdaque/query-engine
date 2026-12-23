package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.execution.SqlValidator.ValidatedQuery;

import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.*;

import java.text.NumberFormat;
import java.util.*;

/** Describes only the statement that ran. No result data or provider calls are needed. */
public final class QueryExplanationService {
    private final ValidatedQuery validated;
    private final PlainSelect select;
    private final List<String> steps = new ArrayList<>();
    private final Set<String> approaches = new HashSet<>();
    private final Map<String, String> outputs = new HashMap<>();
    private final Set<String> subjects = new HashSet<>();
    private final Set<String> verifiedPhrases = new HashSet<>();
    private static final List<String> SMALL_NUMBERS = List.of(
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten");

    // Starts an explanation from the parsed, validated statement.
    private QueryExplanationService(ValidatedQuery validated) {
        this.validated = validated;
        this.select = validated.select;
    }

    // Builds the explanation and includes any result truncation notice.
    public static QueryExplanation explain(ValidatedQuery validated, BusinessRationale rationale, boolean truncated, int rows) {
        var service = new QueryExplanationService(validated);
        service.describe();
        return new QueryExplanation(BusinessRationale.check(
                        rationale, service.approaches, service.subjects, service.verifiedPhrases),
                List.copyOf(service.steps), truncated
                        ? List.of("Only the first " + rows + " rows are shown. More rows matched.")
                        : List.of());
    }

    // Resolves and records the business label for a table.
    private String table(FromItem item) {
        String label = validated.access.label(((Table) item).getFullyQualifiedName());
        subjects.add(label);
        return label;
    }

    // Resolves a column label and adds its table label when joins require it.
    private String field(Expression expression) {
        String key = validated.resolved.get((Column) expression);
        String label = validated.access.label(key).replaceAll("\\bid\\b", "ID");
        subjects.add(label);
        if (select.getJoins() == null) return label;
        String entity = validated.access.label(key.substring(0, key.lastIndexOf('.')));
        return label.toLowerCase(Locale.ROOT).startsWith(entity.toLowerCase(Locale.ROOT) + " ")
                ? label : entity + " " + label;
    }

    // Writes explanation steps in the order the reader follows the query.
    private void describe() {
        steps.add("Start with " + table(select.getFromItem()) + " records.");
        if (select.getJoins() != null) describeJoins();
        if (select.getWhere() != null) steps.add("Include records where " + condition(select.getWhere()) + ".");
        describeGrouping();
        if (validated.staged()) {
            var stage = validated.stage;
            steps.add("Calculate " + projection(select.getSelectItems().getLast().getExpression(), false) + " for each group.");
            if (stage.comparison()) {
                steps.add("Compare totals for " + stage.earlier() + " and " + stage.later()
                        + " by entity. Keep only entities with both totals and show both amounts and the "
                        + stage.operation().name().toLowerCase(Locale.ROOT) + " where positive.");
            } else {
                String partition = field(select.getSelectItems().getFirst().getExpression());
                if (stage.monthly())
                    steps.add("Sum the grouped values per entity by calendar month and year of " + partition + ".");
                steps.add("Keep every entity tied for the " + (stage.lowest() ? "lowest" : "highest") + " value in each "
                        + (stage.monthly() ? "calendar month" : partition) + ".");
            }
            return;
        }
        describeOutputs();
        if (select.getOrderByElements() != null) describeOrder();
        if (select.getLimit() != null) describeLimit();
    }

    // Describes how tables are joined and when unmatched rows survive the join.
    private void describeJoins() {
        for (var join : select.getJoins()) {
            var terms = new StringJoiner(" and ");
            for (var on : SqlValidator.joinTerms(join)) {
                var a = field(on.getLeftExpression());
                var b = field(on.getRightExpression());
                terms.add(a.equalsIgnoreCase(b) ? a : a + " and " + b);
            }
            steps.add("Match " + table(join.getFromItem()) + " records by " + terms
                    + (join.isLeft() ? ", keeping records without a match at this step." : "."));
            approaches.add("RELATED");
            // A later join or condition can remove previously unmatched records.
            if (join.isLeft() && select.getJoins().size() == 1 && select.getWhere() == null)
                approaches.add("KEEP_UNMATCHED");
        }
    }

    // Describes the grouping fields and any filter on the grouped results.
    private void describeGrouping() {
        if (select.getGroupBy() != null) {
            approaches.add("GROUP");
            var groups = new StringJoiner(", ");
            for (var e : select.getGroupBy().getGroupByExpressions()) groups.add(field(e));
            steps.add("Report results separately for each " + groups + ".");
        }
        if (select.getHaving() != null)
            steps.add("Keep only groups where " + condition(select.getHaving()) + ".");
    }

    // Describes each output and registers aliases for the ordering step.
    private void describeOutputs() {
        var items = new StringJoiner(", ");
        boolean details = true;
        for (var item : select.getSelectItems()) {
            String label = projection(item.getExpression(), true);
            if (!(item.getExpression() instanceof Column)) details = false;
            items.add(label);
            if (item.getAlias() != null) outputs.put(item.getAlias().getName(), label);
        }
        if (details && select.getGroupBy() == null) approaches.add("LIST");
        steps.add("Show " + items + ".");
    }

    // Describes sort direction and records when ordering with a limit implies ranking.
    private void describeOrder() {
        var order = new StringJoiner(", then ");
        for (var item : select.getOrderByElements()) {
            var expr = item.getExpression();
            String label = outputs.get(expr.toString());
            if (label == null) label = projection(expr, false);
            order.add(label + (item.isAsc() ? " (ascending)" : " (descending)"));
        }
        steps.add("Sort by " + order + ".");
        if (select.getLimit() != null) {
            approaches.add("RANK");
            approaches.add(select.getOrderByElements().getFirst().isAsc() ? "LOW_FIRST" : "HIGH_FIRST");
        }
    }

    // Describes the row limit and records supported top-N phrases for ranked results.
    private void describeLimit() {
        var limitExpression = select.getLimit().getRowCount();
        String limit = value(limitExpression);
        if (approaches.contains("HIGH_FIRST")) {
            int n = ((Number) boundValue(limitExpression)).intValue();
            verifiedPhrases.add("top " + n);
            if (n < SMALL_NUMBERS.size()) verifiedPhrases.add("top " + SMALL_NUMBERS.get(n));
        }
        steps.add("Return at most " + limit + (limit.equals("1") ? " row." : " rows."));
    }

    // Describes a projected field or supported aggregate.
    private String projection(Expression expr, boolean output) {
        if (expr instanceof Column) return field(expr);
        if (expr instanceof Addition || expr instanceof Subtraction) {
            var op = (BinaryExpression) expr;
            return "(" + projection(op.getLeftExpression(), output)
                    + (op instanceof Addition ? " plus " : " minus ") + projection(op.getRightExpression(), output) + ")";
        }
        if (expr instanceof AnalyticExpression filter)
            return aggregate(filter.getName(), filter.isDistinct(), filter.getExpression(), output)
                    + " where " + condition(filter.getFilterExpression());
        var fn = (Function) expr;
        if (fn.getName().equalsIgnoreCase("COALESCE"))
            return projection(fn.getParameters().get(0), output) + " (zero if missing)";
        return aggregate(fn.getName(), fn.isDistinct(), fn.getParameters().get(0), output);
    }

    private String aggregate(String name, boolean distinct, Expression argument, boolean output) {
        String operation = switch (name.toUpperCase(Locale.ROOT)) {
            case "AVG" -> "AVERAGE";
            case "SUM" -> "TOTAL";
            case "MIN" -> "MINIMUM";
            case "MAX" -> "MAXIMUM";
            case "COUNT" -> distinct ? "UNIQUE_COUNT" : "COUNT";
            default -> throw new IllegalArgumentException("Unknown aggregate");
        };
        if (output) approaches.add(operation);
        if (argument instanceof AllColumns) return "the number of matching records";
        if (argument instanceof CaseExpression c) {
            var branch = c.getWhenClauses().getFirst();
            return aggregate(name, distinct, branch.getThenExpression(), output)
                    + " where " + condition(branch.getWhenExpression())
                    + (c.getElseExpression() instanceof LongValue ? " (zero otherwise)" : "");
        }
        String label = field(argument);
        return switch (operation) {
            case "UNIQUE_COUNT" -> "the number of distinct " + label + " values, counting each only once";
            case "COUNT" -> "the number of records with a recorded " + label;
            default -> "the " + operation.toLowerCase(Locale.ROOT) + " " + label;
        };
    }

    // Describes a filter, conjunction, or related-record lookup.
    private String condition(Expression expr) {
        if (expr instanceof ParenthesedExpressionList<?> group) return "(" + condition(group.get(0)) + ")";
        if (expr instanceof OrExpression or)
            return condition(or.getLeftExpression()) + " or " + condition(or.getRightExpression());
        if (expr instanceof AndExpression and)
            return condition(and.getLeftExpression()) + " and " + condition(and.getRightExpression());
        if (expr instanceof IsNullExpression test) {
            approaches.add("FILTER");
            return field(test.getLeftExpression()) + (test.isNot() ? " is recorded" : " is missing");
        }
        if (expr instanceof InExpression in) {
            approaches.add("ANY_MATCH");
            return lookup(in.getLeftExpression(), (ParenthesedSelect) in.getRightExpression(), true);
        }
        var comparison = (BinaryExpression) expr;
        if (comparison.getRightExpression() instanceof ParenthesedSelect sub)
            return lookup(comparison.getLeftExpression(), sub, false);
        approaches.add("FILTER");
        String relation = switch (comparison.getStringExpression()) {
            case "=" -> "is";
            case "<>" -> "is different from";
            case ">" -> "is greater than";
            case ">=" -> "is at least";
            case "<" -> "is less than";
            case "<=" -> "is at most";
            default -> throw new IllegalArgumentException("Unknown comparison");
        };
        var left = comparison.getLeftExpression();
        String measure = projection(left, true);
        var right = comparison.getRightExpression();
        if (right instanceof Function || AggregateExpressions.extended(right))
            return measure + " " + relation + " " + projection(right, true);
        String bound = value(comparison.getRightExpression());
        recordThresholdPhrase(comparison, bound);
        return measure + " " + relation + " " + bound;
    }

    // Records threshold wording when a single filter identifies the corresponding field.
    private void recordThresholdPhrase(BinaryExpression comparison, String bound) {
        // With several filters the same number could refer to a different field.
        if ((comparison == select.getWhere() || comparison == select.getHaving())
                && boundValue(comparison.getRightExpression()) instanceof Number) {
            switch (comparison.getStringExpression()) {
                case ">" -> verifiedPhrases.add("above " + bound);
                case "<" -> verifiedPhrases.add("below " + bound);
                case ">=" -> verifiedPhrases.add("at least " + bound);
                case "<=" -> verifiedPhrases.add("at most " + bound);
            }
        }
    }

    // Describes how a subquery selects or matches related records.
    private String lookup(Expression outer, ParenthesedSelect sub, boolean any) {
        var inner = (PlainSelect) sub.getSelect();
        approaches.add("RELATED");
        String key = validated.resolved.get((Column) outer);
        String base = ((Table) select.getFromItem()).getFullyQualifiedName();
        // A membership test on a parent key cannot multiply the parent. A different join could.
        if (any && select.getJoins() == null && validated.access.primaryKey(base)
                .filter(id -> key.equals(base + "." + id)).isPresent()) {
            approaches.add("PARENT_ONCE");
            return "at least one related " + table(inner.getFromItem()) + " record qualifies ("
                    + condition(inner.getWhere()) + ")";
        }
        return field(outer) + " matches " + (any ? "at least one" : "the single")
                + " " + field(inner.getSelectItem(0).getExpression()) + " from "
                + table(inner.getFromItem()) + " records where " + condition(inner.getWhere());
    }

    // Reads a value from a literal limit or named binding.
    private Object boundValue(Expression expression) {
        if (expression instanceof LongValue limit) return limit.getValue();
        return validated.query().values().get(((JdbcNamedParameter) expression).getName());
    }

    // Formats a bound value for display.
    private String value(Expression expression) {
        Object value = boundValue(expression);
        if (value instanceof Number number) {
            var format = NumberFormat.getNumberInstance(Locale.ENGLISH);
            format.setMaximumFractionDigits(12);
            return format.format(number);
        }
        if (value instanceof Boolean flag) return flag ? "Yes" : "No";
        return value instanceof String ? "“" + value + "”" : value.toString();
    }
}
