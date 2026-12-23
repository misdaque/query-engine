package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.JdbcNamedParameter;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.PlainSelect;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** A distinct-count equality on an inner join cannot detect missing child records. */
final class CoverageJoin {
    private CoverageJoin() {}

    private static final Pattern UNIVERSAL = Pattern.compile("(?i)\\b(every|each|all)\\b");
    private static final Pattern NEGATED = Pattern.compile("(?i)\\b(not|never|none|without|except|no)\\b");

    // Only repair a terminal child used solely to test coverage, with an independent
    // minimum count on the preserved parent. Anything ambiguous goes back to generation.
    static boolean canPreserveParent(String question, PlainSelect select, Join join,
            Map<Column, String> resolved, Access access) {
        if (!UNIVERSAL.matcher(question).find() || NEGATED.matcher(question).find()
                || join != select.getJoins().getLast()
                || select.getSelectItems().stream().anyMatch(i -> !(i.getExpression() instanceof Column))
                || !(select.getHaving() instanceof AndExpression and)) return false;

        var threshold = and.getLeftExpression() instanceof EqualsTo
                ? and.getRightExpression() : and.getLeftExpression();
        if (!(threshold instanceof GreaterThanEquals minimum)
                || !(minimum.getRightExpression() instanceof JdbcNamedParameter)
                || !(minimum.getLeftExpression() instanceof Function count) || !count.isDistinct()) return false;

        String parentKey = resolved.get(count.getParameters().get(0));
        String child = ((Table) join.getFromItem()).getFullyQualifiedName();
        // Exactly two references: the ON equality and the compared COUNT(DISTINCT fk).
        if (resolved.values().stream().filter(f -> f.startsWith(child + ".")).count() != 2) return false;
        var on = (EqualsTo) join.getOnExpressions().iterator().next();
        var endpoints = Set.of(resolved.get(on.getLeftExpression()), resolved.get(on.getRightExpression()));
        return endpoints.contains(parentKey) && access.joins().stream().anyMatch(link ->
                link.columns().size() == 1 && link.source().equals(child)
                        && endpoints.contains(child + "." + link.columns().getFirst().sourceColumn())
                        && parentKey.equals(link.target() + "." + link.columns().getFirst().targetColumn()));
    }
}
