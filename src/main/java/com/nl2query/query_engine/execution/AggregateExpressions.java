package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.BindingIssue.Clause;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.execution.SqlValidator.Check;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.*;
import net.sf.jsqlparser.expression.operators.conditional.*;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.AllColumns;

import java.util.*;

/** Restricted numeric expressions. Each node is rebuilt from verified children. */
final class AggregateExpressions {
    private final Check check;
    private final Set<String> unaggregated = new HashSet<>();
    private boolean used;

    AggregateExpressions(Check check) {
        this.check = check;
    }

    record Value(String sql, String type, boolean aggregate, String operation) {}

    static boolean extended(Expression e) {
        return e instanceof Addition || e instanceof Subtraction || e instanceof AnalyticExpression
                || e instanceof Function fn && ("COALESCE".equalsIgnoreCase(fn.getName())
                    || fn.getParameters() != null && fn.getParameters().stream().anyMatch(CaseExpression.class::isInstance));
    }

    void recordColumn(Check.Field field) {
        unaggregated.add(field.table() + "." + field.name());
    }

    void verifyGrouping(Set<String> groups) {
        if (!used) return;
        for (String field : unaggregated) {
            if (groups.contains(field)) continue;
            String table = field.substring(0, field.lastIndexOf('.'));
            var keys = check.access.primaryKey(table).map(List::of)
                    .orElse(check.access.compositeKeys().getOrDefault(table, List.of()));
            if (keys.isEmpty() || !keys.stream().allMatch(k -> groups.contains(table + "." + k)))
                throw new SqlCandidateException(Reason.GROUPING);
        }
    }

    Value measure(Expression e) {
        used = true;
        var result = value(e, 0);
        if (!result.aggregate()) throw new SqlCandidateException(Reason.CALCULATION);
        return result;
    }

    private Value value(Expression e, int depth) {
        if (depth > 6) throw new SqlCandidateException(Reason.GRAMMAR);
        if (e instanceof Column) {
            var field = check.field(e);
            recordColumn(field);
            return new Value(field.sql(), numeric(check.fieldType(field)), false, null);
        }
        if (e instanceof Addition || e instanceof Subtraction) {
            var op = (BinaryExpression) e;
            var left = value(op.getLeftExpression(), depth + 1);
            var right = value(op.getRightExpression(), depth + 1);
            if (!left.aggregate() && !right.aggregate()) throw new SqlCandidateException(Reason.CALCULATION);
            String type = left.type().equals(right.type()) ? left.type()
                    : left.type().equals("NUMERIC") || right.type().equals("NUMERIC") ? "NUMERIC" : "BIGINT";
            return new Value(left.sql() + " " + op.getStringExpression() + " " + right.sql(), type, true, null);
        }
        if (e instanceof AnalyticExpression filter) {
            if (filter.getType() != AnalyticType.FILTER_ONLY || filter.getFilterExpression() == null)
                throw new SqlCandidateException(Reason.GRAMMAR);
            var base = aggregate(filter.getName(), filter.isDistinct(), filter.getExpression());
            return new Value(base.sql() + " FILTER (WHERE " + predicate(filter.getFilterExpression(), 0) + ")",
                    base.type(), true, base.operation());
        }
        if (!(e instanceof Function fn) || fn.getParameters() == null)
            throw new SqlCandidateException(Reason.EXPRESSION);
        var args = fn.getParameters();
        if ("COALESCE".equalsIgnoreCase(fn.getName())) {
            if (args.size() != 2 || fn.isDistinct()) throw new SqlCandidateException(Reason.EXPRESSION);
            var first = value(args.get(0), depth + 1);
            if (!first.aggregate()) throw new SqlCandidateException(Reason.EXPRESSION);
            String fallback = zero(args.get(1), first.type());
            return new Value("COALESCE(" + first.sql() + ", " + fallback + ")", first.type(), true, "COALESCE");
        }
        if (args.size() != 1) throw new SqlCandidateException(Reason.EXPRESSION);
        return aggregate(fn.getName(), fn.isDistinct(), args.get(0));
    }

    private String zero(Expression e, String type) {
        if (e instanceof LongValue n && n.getStringValue().equals("0")) return "0";
        if (e instanceof JdbcNamedParameter p) {
            String sql = check.parameter(p, type, Clause.COALESCE, "COALESCE");
            if (new java.math.BigDecimal(check.query.values().get(p.getName()).toString()).signum() == 0) return sql;
        }
        throw new SqlCandidateException(Reason.EXPRESSION);
    }

    private String numeric(String type) {
        if (!Check.NUMERIC_TYPES.contains(type)) throw new SqlCandidateException(Reason.EXPRESSION);
        return type;
    }

    private Value aggregate(String function, boolean distinct, Expression argument) {
        String name = function.toUpperCase(Locale.ROOT);
        if (!Set.of("COUNT", "SUM", "AVG", "MIN", "MAX").contains(name))
            throw new SqlCandidateException(Reason.EXPRESSION);
        if (argument instanceof AllColumns && name.equals("COUNT") && !distinct)
            return new Value("COUNT(*)", "BIGINT", true, name);
        String prefix = "", suffix = "";
        if (argument instanceof CaseExpression c) {
            if (c.getSwitchExpression() != null || c.getWhenClauses().size() != 1)
                throw new SqlCandidateException(Reason.EXPRESSION);
            var branch = c.getWhenClauses().getFirst();
            prefix = "CASE WHEN " + predicate(branch.getWhenExpression(), 0) + " THEN ";
            argument = branch.getThenExpression();
            if (c.getElseExpression() == null) suffix = " END";
            else if (c.getElseExpression() instanceof NullValue) suffix = " ELSE NULL END";
            else if (name.equals("SUM") && c.getElseExpression() instanceof LongValue n && n.getStringValue().equals("0"))
                suffix = " ELSE 0 END";
            else throw new SqlCandidateException(Reason.EXPRESSION);
        }
        var field = check.field(argument);
        if (distinct && (!name.equals("COUNT") || !check.isEntityKey(field)))
            throw new SqlCandidateException(Reason.DISTINCT);
        String type = name.equals("COUNT") ? "BIGINT" : numeric(check.aggregateType(name, field));
        return new Value(name + "(" + (distinct ? "DISTINCT " : "") + prefix + field.sql() + suffix + ")",
                type, true, name);
    }

    private String predicate(Expression e, int depth) {
        if (depth > 8) throw new SqlCandidateException(Reason.EXPRESSION);
        if (e instanceof ParenthesedExpressionList<?> group && group.size() == 1)
            return "(" + predicate(group.get(0), depth + 1) + ")";
        if (e instanceof AndExpression || e instanceof OrExpression) {
            var op = (BinaryExpression) e;
            return predicate(op.getLeftExpression(), depth + 1) + (e instanceof AndExpression ? " AND " : " OR ")
                    + predicate(op.getRightExpression(), depth + 1);
        }
        return check.condition(e, false, Clause.FILTER);
    }
}
