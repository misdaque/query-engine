package com.nl2query.query_engine.execution;

import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.PlainSelect;

import java.util.List;

/** An unmatched left row contributes zero to COUNT(right.column). Only a strictly
 * positive lower bound proves that dropping such rows preserves every result. */
final class CountJoin {
    private CountJoin() {}

    static boolean moveNullTest(PlainSelect select, ParameterizedQuery query) {
        if (select.getJoins() == null || select.getJoins().size() != 1 || select.getWhere() != null
                || select.getGroupBy() == null || !(select.getHaving() instanceof BinaryExpression cutoff)
                || !(cutoff instanceof GreaterThanEquals || cutoff instanceof GreaterThan)
                || !(cutoff.getLeftExpression() instanceof Function count)
                || !"COUNT".equalsIgnoreCase(count.getName()) || count.getParameters() == null
                || count.getParameters().size() != 1 || !(count.getParameters().get(0) instanceof Column counted))
            return false;
        // An unmatched row could still affect COUNT(*), a second measure or an ordering aggregate.
        if (select.getOrderByElements() != null || select.getSelectItems().stream().anyMatch(item ->
                !(item.getExpression() instanceof Column) && !item.getExpression().toString().equalsIgnoreCase(count.toString())))
            return false;
        var join = select.getJoins().getFirst();
        if (!join.isLeft() || join.isOuter() || !(join.getFromItem() instanceof Table child)
                || join.getOnExpressions().size() != 1
                || !(join.getOnExpressions().iterator().next() instanceof AndExpression on)
                || !(on.getRightExpression() instanceof IsNullExpression test)
                || !(test.getLeftExpression() instanceof Column filtered)) return false;
        if (!join.toString().equalsIgnoreCase("LEFT JOIN " + child + " ON " + on)) return false;
        String alias = child.getAlias() == null ? child.getName() : child.getAlias().getName();
        if (counted.getTable() == null || filtered.getTable() == null
                || !alias.equals(counted.getTable().getName()) || !alias.equals(filtered.getTable().getName()))
            return false;
        long threshold;
        if (cutoff.getRightExpression() instanceof JdbcNamedParameter p
                && query.values().get(p.getName()) instanceof Long value) threshold = value;
        else if (cutoff.getRightExpression() instanceof LongValue value) threshold = value.getValue();
        else return false;
        if (threshold < 0 || (threshold == 0 && cutoff instanceof GreaterThanEquals)) return false;

        // The remaining ON must still match a complete approved relationship on revalidation.
        join.setOnExpressions(List.of(on.getLeftExpression()));
        join.setLeft(false);
        join.setInner(true);
        select.setWhere(test);
        return true;
    }
}
