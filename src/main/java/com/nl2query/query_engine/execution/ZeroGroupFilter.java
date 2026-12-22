package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.execution.SqlValidator.ValidatedQuery;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;

import java.util.regex.Pattern;

/** Preserve the requested population when a child equality would discard empty groups. */
final class ZeroGroupFilter {
    private ZeroGroupFilter() {}

    private static final Pattern INCLUDE = Pattern.compile(
            "(?i)\\binclud(?:e|ing)\\b[^.?!]{0,80}\\b(?:zero|no)\\b");
    private static final Pattern NEGATION = Pattern.compile("(?i)\\b(?:not|never|exclude|except|only)\\b");

    static boolean move(ValidatedQuery checked, String question) {
        var select = checked.select;
        if (!(select.getWhere() instanceof EqualsTo equality)
                || !(equality.getRightExpression() instanceof JdbcNamedParameter)
                || select.getJoins() == null || select.getJoins().stream().anyMatch(j -> !j.isLeft())
                || select.getGroupBy() == null || select.getHaving() != null
                || !INCLUDE.matcher(question).find() || NEGATION.matcher(question).find()) return false;
        String root = ((Table) select.getFromItem()).getFullyQualifiedName() + ".";
        String last = ((Table) select.getJoins().getLast().getFromItem()).getFullyQualifiedName() + ".";
        if (!checked.resolved.get(equality.getLeftExpression()).startsWith(last)) return false;
        for (var e : select.getGroupBy().getGroupByExpressions())
            if (!checked.resolved.get(e).startsWith(root)) return false;
        if (select.getOrderByElements() != null
                && select.getOrderByElements().stream().anyMatch(o -> !(o.getExpression() instanceof Column)))
            return false;
        Function total = null;
        for (var item : select.getSelectItems()) {
            if (item.getExpression() instanceof Column) continue;
            if (total != null || !(item.getExpression() instanceof Function fn)
                    || !fn.getName().equalsIgnoreCase("COALESCE")) return false;
            total = fn;
        }
        if (total == null || !(total.getParameters().get(0) instanceof Function sum)
                || !sum.getName().equalsIgnoreCase("SUM") || !(sum.getParameters().get(0) instanceof Column amount)
                || checked.resolved.get(amount).startsWith(root)) return false;
        var filtered = new AnalyticExpression(sum);
        filtered.setType(AnalyticType.FILTER_ONLY);
        filtered.setFilterExpression(equality);
        total.setParameters(filtered, total.getParameters().get(1));
        select.setWhere(null);
        return true;
    }
}
