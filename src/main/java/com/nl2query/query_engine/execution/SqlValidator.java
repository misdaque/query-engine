package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.Problem;
import com.nl2query.query_engine.schema.Catalog.Access;

import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.*;
import net.sf.jsqlparser.statement.select.*;

import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Parses generated and cached SQL with JSqlParser and accepts a single supported SELECT. It
 * checks tables, columns, joins, expressions, and parameters against the current access rules
 * before issuing a ValidatedQuery.
 */
@Component
public class SqlValidator {
    /**
     * Wraps a query that passed SQL validation. Only SqlValidator can create this input to
     * QueryExecutor.
     */
    public static final class ValidatedQuery {
        private final Query query;

        private ValidatedQuery(Query query) {
            this.query = query;
        }

        Query query() {
            return query;
        }
    }

    public ValidatedQuery validate(Query query, Access access) {
        String sql = query.sql();
        if (!sql.matches("[a-zA-Z0-9_.,:()*/=<>! \\n\\r\\t]+")
                || sql.contains("/*")
                || sql.contains("*/")
                || sql.chars().filter(c -> c == '(').count() > 24
                || sql.split("\\s+").length > 300) throw Problem.rejected();
        try {
            var statements = CCJSqlParserUtil.parseStatements(sql);
            if (statements.size() != 1 || !(statements.get(0) instanceof PlainSelect select))
                throw Problem.rejected();
            new Check(access, query).verify(select);
            return new ValidatedQuery(query);
        } catch (Exception e) {
            throw Problem.rejected();
        }
    }

    /**
     * Tracks table aliases, output labels, and parameter names for one statement. Reconstructing
     * the supported SQL exposes any unhandled clauses or extra tokens.
     */
    private static class Check {
        final Access access;
        final Query query;
        final Map<String, String> tables = new HashMap<>();
        final Set<String> slots = new HashSet<>(), labels = new HashSet<>();

        Check(Access access, Query query) {
            this.access = access;
            this.query = query;
        }

        String identifier(String name) {
            if (name == null || !name.matches("[a-z][a-z0-9_]{0,49}")) throw Problem.rejected();
            return name;
        }

        String alias(Alias alias) {
            return alias == null
                    ? ""
                    : (alias.isUseAs() ? " AS " : " ") + identifier(alias.getName());
        }

        String table(FromItem item) {
            if (!(item instanceof Table t)) throw Problem.rejected();
            String full = identifier(t.getSchemaName()) + "." + identifier(t.getName());
            String key = t.getAlias() == null ? t.getName() : identifier(t.getAlias().getName());
            if (!access.columns().containsKey(full)
                    || tables.containsValue(full)
                    || tables.put(key, full) != null) throw Problem.rejected();
            return full + alias(t.getAlias());
        }

        /**
         * Associates a column expression with its resolved physical table and column name for
         * access and join checks.
         */
        record Field(String sql, String table, String name) {}

        Field field(Expression expression) {
            if (!(expression instanceof Column col)) throw Problem.rejected();
            String name = identifier(col.getColumnName());
            String prefix = col.getTable() == null ? null : identifier(col.getTable().getName());
            var matches =
                    tables.entrySet().stream()
                            .filter(e -> prefix == null || prefix.equals(e.getKey()))
                            .filter(e -> access.columns().get(e.getValue()).containsKey(name))
                            .toList();
            if (matches.size() != 1) throw Problem.rejected();
            return new Field(
                    prefix == null ? name : prefix + "." + name,
                    matches.getFirst().getValue(),
                    name);
        }

        String join(Join join) {
            var previous = Set.copyOf(tables.values());
            String right = table(join.getFromItem());
            if (join.getOnExpressions().size() != 1
                    || !(join.getOnExpressions().iterator().next() instanceof EqualsTo eq))
                throw Problem.rejected();
            var a = field(eq.getLeftExpression());
            var b = field(eq.getRightExpression());
            if (previous.contains(a.table()) == previous.contains(b.table()))
                throw Problem.rejected();
            if (a.table().equals(b.table())
                    || !a.name().equals(b.name())
                    || access.joins().stream()
                            .noneMatch(
                                    l ->
                                            l.key().equals(a.name())
                                                    && Set.of(a.table(), b.table())
                                                            .equals(
                                                                    Set.of(
                                                                            l.source(),
                                                                            l.target()))))
                throw Problem.rejected();
            String kind = join.isLeft() ? " LEFT" : join.isInner() ? " INNER" : "";
            return kind + " JOIN " + right + " ON " + a.sql() + " = " + b.sql();
        }

        String parameter(Expression expression, String type) {
            if (!(expression instanceof JdbcNamedParameter param)) throw Problem.rejected();
            String name = identifier(param.getName());
            if (!type.equals(query.types().get(name))) throw Problem.rejected();
            slots.add(name);
            return ":" + name;
        }

        String condition(Expression expr) {
            if (expr instanceof AndExpression and)
                return condition(and.getLeftExpression())
                        + " AND "
                        + condition(and.getRightExpression());
            if (!(expr instanceof BinaryExpression comparison)
                    || !Set.of("=", "<>", "<", "<=", ">", ">=")
                            .contains(comparison.getStringExpression())) throw Problem.rejected();
            var c = field(comparison.getLeftExpression());
            String type =
                    switch (access.columns().get(c.table()).get(c.name())) {
                        case "numeric" -> "NUMERIC";
                        case "int4" -> "INTEGER";
                        case "varchar", "text" -> "VARCHAR";
                        case "date" -> "DATE";
                        case "bool" -> "BOOLEAN";
                        default -> throw Problem.rejected();
                    };
            return c.sql()
                    + " "
                    + comparison.getStringExpression()
                    + " "
                    + parameter(comparison.getRightExpression(), type);
        }

        String projection(Expression expr) {
            if (expr instanceof Column) return field(expr).sql();
            if (expr instanceof Function fn) {
                String name = fn.getName().toUpperCase(Locale.ROOT);
                if (!Set.of("COUNT", "SUM", "AVG", "MIN", "MAX").contains(name))
                    throw Problem.rejected();
                if (name.equals("COUNT") && fn.toString().equalsIgnoreCase("COUNT(*)"))
                    return "COUNT(*)";
                if (fn.getParameters().size() != 1) throw Problem.rejected();
                return name + "(" + field(fn.getParameters().get(0)).sql() + ")";
            }
            if (access.percentage()
                    && expr instanceof net.sf.jsqlparser.expression.operators.arithmetic.Division) {
                String qualifier =
                        tables.entrySet().stream()
                                .filter(e -> e.getValue().equals("academic.marks"))
                                .findFirst()
                                .orElseThrow()
                                .getKey();
                for (String prefix : List.of("", qualifier + ".")) {
                    String metric =
                            "SUM("
                                    + prefix
                                    + "marks_obtained) * 100.0 / NULLIF(SUM("
                                    + prefix
                                    + "max_marks), 0)";
                    if (compact(metric).equals(compact(expr.toString()))) return metric;
                }
            }
            throw Problem.rejected();
        }

        String compact(String sql) {
            return sql.toLowerCase(Locale.ROOT)
                    .replaceAll("\\s+", " ")
                    .replaceAll("\\s*([(),.*/=<>])\\s*", "$1");
        }

        void verify(PlainSelect select) {
            StringBuilder from = new StringBuilder(" FROM " + table(select.getFromItem()));
            if (select.getJoins() != null) for (var j : select.getJoins()) from.append(join(j));
            var items = new StringJoiner(", ");
            for (var item : select.getSelectItems()) {
                items.add(projection(item.getExpression()) + alias(item.getAlias()));
                if (item.getAlias() != null && !labels.add(item.getAlias().getName()))
                    throw Problem.rejected();
            }
            var expected = new StringBuilder("SELECT " + items).append(from);
            if (select.getWhere() != null)
                expected.append(" WHERE ").append(condition(select.getWhere()));
            if (select.getGroupBy() != null) {
                var group = new StringJoiner(", ");
                for (var e : select.getGroupBy().getGroupByExpressions()) group.add(field(e).sql());
                expected.append(" GROUP BY ").append(group);
            }
            if (select.getOrderByElements() != null) {
                var order = new StringJoiner(", ");
                for (var o : select.getOrderByElements()) {
                    var e = o.getExpression();
                    String value = labels.contains(e.toString()) ? e.toString() : projection(e);
                    order.add(value + (o.isAscDescPresent() ? (o.isAsc() ? " ASC" : " DESC") : ""));
                }
                expected.append(" ORDER BY ").append(order);
            }
            if (select.getLimit() != null) {
                var limit = select.getLimit().getRowCount();
                String value =
                        limit instanceof LongValue ? limit.toString() : parameter(limit, "INTEGER");
                int n =
                        Integer.parseInt(
                                value.startsWith(":")
                                        ? query.values().get(value.substring(1)).toString()
                                        : value);
                if (n < 1 || n > 1000) throw Problem.rejected();
                expected.append(" LIMIT ").append(value);
            }
            if (!slots.equals(query.values().keySet())
                    || !compact(query.sql()).equals(compact(expected.toString())))
                throw Problem.rejected();
        }
    }
}
