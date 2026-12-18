package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.StudentPercentage;

import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.Division;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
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
        private final ParameterizedQuery query;

        // Keep the parsed statement and resolved columns inside the execution package.
        // JDBC still receives only the original, immutable parameterized query.
        final PlainSelect select;
        final Map<Column, String> resolved;
        final Access access;

        private ValidatedQuery(Check check, PlainSelect select) {
            this.query = check.query;
            this.select = select;
            this.resolved = Collections.unmodifiableMap(check.resolved);
            this.access = check.access;
        }

        ParameterizedQuery query() {
            return query;
        }
    }

    public ValidatedQuery validate(ParameterizedQuery query, Access access) {
        String sql = query.sql();
        if (sql.contains("'")) throw new SqlCandidateException(Reason.LITERAL);
        if (!sql.matches("[a-zA-Z0-9_.,:()*/=<>! \\n\\r\\t]+")
                || sql.contains("/*")
                || sql.contains("*/")
                || sql.chars().filter(c -> c == '(').count() > 24
                || sql.split("\\s+").length > 300) throw new SqlCandidateException(Reason.GRAMMAR);
        try {
            var statements = CCJSqlParserUtil.parseStatements(sql);
            if (statements.size() != 1 || !(statements.get(0) instanceof PlainSelect select))
                throw new SqlCandidateException(Reason.GRAMMAR);
            var check = new Check(access, query, null);
            check.verify(select);
            return new ValidatedQuery(check, select);
        } catch (SqlCandidateException e) {
            throw e;
        } catch (Exception e) {
            throw new SqlCandidateException(Reason.GRAMMAR);
        }
    }

    /**
     * Normalize a literal-only model response. Check the original syntax against the same grammar
     * while replacing only recognized literal nodes. This cannot issue a ValidatedQuery.
     * The orchestrator validates the resulting template against fresh access before execution.
     */
    public ParameterizedQuery parameterize(String raw, Access access) {
        try {
            var original = new ParameterizedQuery(raw, Map.of(), Map.of());
            String sql = original.sql();
            if (!sql.regionMatches(true, 0, "SELECT", 0, 6)
                    || sql.contains("/*") || sql.contains("*/") || sql.contains("--")
                    || sql.contains("\\") || sql.contains("$") || sql.contains("\u0000")
                    || sql.chars().filter(c -> c == '(').count() > 24
                    || sql.split("\\s+").length > 300)
                throw new SqlCandidateException(Reason.GRAMMAR);
            var statements = CCJSqlParserUtil.parseStatements(sql);
            if (statements.size() != 1 || !(statements.get(0) instanceof PlainSelect select))
                throw new SqlCandidateException(Reason.GRAMMAR);
            var bindings = new LiteralBindings();
            new Check(access, original, bindings).verify(select);
            return bindings.query(select);
        } catch (SqlCandidateException e) {
            throw e;
        } catch (ApiException e) {
            throw new SqlCandidateException(Reason.BINDING);
        } catch (Exception e) {
            throw new SqlCandidateException(Reason.GRAMMAR);
        }
    }

    /**
     * Tracks table aliases, output labels, and parameter names for one statement. Reconstructing
     * the supported SQL exposes any unhandled clauses or extra tokens.
     */
    private static class Check {
        final Access access;
        final ParameterizedQuery query;
        final Map<String, String> tables = new HashMap<>();
        final Map<Column, String> resolved = new IdentityHashMap<>();
        final Set<String> slots = new HashSet<>(), labels = new HashSet<>();

        final LiteralBindings literals;
        boolean simpleProjection;

        Check(Access access, ParameterizedQuery query, LiteralBindings literals) {
            this.literals = literals;
            this.access = access;
            this.query = query;
        }

        String identifier(String name) {
            if (name == null || !name.matches("[a-z_][a-z0-9_]{0,62}")) throw new SqlCandidateException(Reason.GRAMMAR);
            return name;
        }

        String alias(Alias alias) {
            return alias == null
                    ? ""
                    : (alias.isUseAs() ? " AS " : " ") + identifier(alias.getName());
        }

        String table(FromItem item) {
            if (!(item instanceof Table t)) throw new SqlCandidateException(Reason.TABLE);
            String full = identifier(t.getSchemaName()) + "." + identifier(t.getName());
            String key = t.getAlias() == null ? t.getName() : identifier(t.getAlias().getName());
            if (!access.columns().containsKey(full)
                    || tables.containsValue(full)
                    || tables.put(key, full) != null) throw new SqlCandidateException(Reason.TABLE);
            return full + alias(t.getAlias());
        }

        /**
         * Associates a column expression with its resolved physical table and column name for
         * access and join checks.
         */
        record Field(String sql, String table, String name) {}

        Field field(Expression expression) {
            if (!(expression instanceof Column col)) throw new SqlCandidateException(Reason.FIELD);
            String name = identifier(col.getColumnName());
            String prefix = col.getTable() == null ? null : identifier(col.getTable().getName());
            var matches =
                    tables.entrySet().stream()
                            .filter(e -> prefix == null || prefix.equals(e.getKey()))
                            .filter(e -> access.columns().get(e.getValue()).containsKey(name))
                            .toList();
            if (matches.size() != 1) throw new SqlCandidateException(Reason.FIELD);
            String table = matches.getFirst().getValue();
            resolved.put(col, table + "." + name);
            String original = prefix == null ? name : prefix + "." + name;
            if (literals != null && prefix != null) {
                // Completion models often emit schema.table.column. Verify the whole
                // qualifier before shortening it for the existing template grammar.
                if (col.getTable().getSchemaName() != null) {
                    if (!table.equals(col.getTable().getFullyQualifiedName()))
                        throw new SqlCandidateException(Reason.FIELD);
                    original = table + "." + name;
                }
                literals.qualify(col, simpleProjection ? null : prefix);
            }
            return new Field(original, table, name);
        }

        String join(Join join) {
            var previous = Set.copyOf(tables.values());
            String right = table(join.getFromItem());
            if (join.getOnExpressions().size() != 1
                    || !(join.getOnExpressions().iterator().next() instanceof EqualsTo eq))
                throw new SqlCandidateException(Reason.LINK);
            var a = field(eq.getLeftExpression());
            var b = field(eq.getRightExpression());
            if (previous.contains(a.table()) == previous.contains(b.table()))
                throw new SqlCandidateException(Reason.LINK);
            requireLink(a, b);
            String kind = join.isLeft() ? " LEFT" : join.isInner() ? " INNER" : "";
            return kind + " JOIN " + right + " ON " + a.sql() + " = " + b.sql();
        }

        void requireLink(Field a, Field b) {
            if (a.table().equals(b.table()) || access.joins().stream().noneMatch(link ->
                    link.matches(a.table(), a.name(), b.table(), b.name())
                            || link.matches(b.table(), b.name(), a.table(), a.name())))
                throw new SqlCandidateException(Reason.LINK);
        }

        // Each lookup resolves its own aliases. Only its validated parameter names escape.
        String lookup(Field outer, String operator, Expression right) {
            if (!(right instanceof ParenthesedSelect sub)
                    || !(sub.getSelect() instanceof PlainSelect select)
                    || select.getSelectItems().size() != 1
                    || select.getWhere() == null
                    || select.getJoins() != null)
                throw new SqlCandidateException(Reason.LOOKUP);
            var inner = new Check(access, query, literals);
            String table = inner.table(select.getFromItem());
            Field key = inner.field(select.getSelectItem(0).getExpression());
            requireLink(outer, key);
            String filter = inner.condition(select.getWhere(), false);
            slots.addAll(inner.slots);
            resolved.putAll(inner.resolved);
            return outer.sql() + operator + "(SELECT " + key.sql() + " FROM " + table
                    + " WHERE " + filter + ")";
        }

        String parameter(Expression expression, String type) {
            if (!(expression instanceof JdbcNamedParameter param)) throw new SqlCandidateException(Reason.BINDING);
            String name = identifier(param.getName());
            if (!type.equals(query.types().get(name))) throw new SqlCandidateException(Reason.BINDING);
            slots.add(name);
            return ":" + name;
        }

        String comparisonValue(BinaryExpression comparison, String type, String name) {
            var value = comparison.getRightExpression();
            if (literals == null) return parameter(value, type);
            comparison.setRightExpression(literals.bind(value, type, name));
            // Reconstruct the input for the grammar comparison, never for JDBC.
            return value.toString();
        }

        BinaryExpression comparison(Expression expr, Reason failure) {
            if (!(expr instanceof BinaryExpression comparison)
                    || !Set.of("=", "<>", "<", "<=", ">", ">=")
                            .contains(comparison.getStringExpression())) throw new SqlCandidateException(failure);
            return comparison;
        }

        String condition(Expression expr, boolean allowLookup) {
            if (expr instanceof AndExpression and)
                return condition(and.getLeftExpression(), allowLookup)
                        + " AND "
                        + condition(and.getRightExpression(), allowLookup);
            if (expr instanceof InExpression in) {
                if (!allowLookup || in.isNot()) throw new SqlCandidateException(Reason.LOOKUP);
                return lookup(field(in.getLeftExpression()), " IN ", in.getRightExpression());
            }
            var comparison = comparison(expr, Reason.GRAMMAR);
            if (comparison.getLeftExpression() instanceof Function || comparison.getLeftExpression() instanceof Division)
                throw new SqlCandidateException(Reason.HAVING);
            var c = field(comparison.getLeftExpression());
            if (comparison.getRightExpression() instanceof ParenthesedSelect sub) {
                if (!allowLookup || !(comparison instanceof EqualsTo))
                    throw new SqlCandidateException(Reason.LOOKUP);
                return lookup(c, " = ", sub);
            }
            return c.sql() + " " + comparison.getStringExpression() + " "
                    + comparisonValue(comparison, fieldType(c), c.name());
        }

        String fieldType(Field c) {
            return switch (access.columns().get(c.table()).get(c.name())) {
                case "numeric" -> "NUMERIC";
                case "int2", "int4" -> "INTEGER";
                case "int8" -> "BIGINT";
                case "uuid" -> "UUID";
                case "varchar", "text" -> "VARCHAR";
                case "date" -> "DATE";
                case "bool" -> "BOOLEAN";
                default -> throw new SqlCandidateException(Reason.GRAMMAR);
            };
        }

        // HAVING accepts the same audited aggregate expressions as SELECT. No aliases,
        // raw columns, subqueries, literal cutoffs or arbitrary arithmetic.
        String having(Expression expr) {
            if (expr instanceof AndExpression and)
                return having(and.getLeftExpression()) + " AND " + having(and.getRightExpression());
            var comparison = comparison(expr, Reason.HAVING);
            var left = comparison.getLeftExpression();
            if (!(left instanceof Function || left instanceof Division))
                throw new SqlCandidateException(Reason.HAVING);
            String aggregate = projection(left);
            String type = left instanceof Function fn ? aggregateType(fn) : "NUMERIC";
            return aggregate + " " + comparison.getStringExpression() + " "
                    + comparisonValue(comparison, type, "threshold");
        }

        String aggregateType(Function fn) {
            String name = fn.getName().toUpperCase(Locale.ROOT);
            if (name.equals("COUNT")) return "BIGINT";
            String input = fieldType(field(fn.getParameters().get(0)));
            if ((name.equals("MIN") || name.equals("MAX")) && !Set.of("BOOLEAN", "UUID").contains(input))
                return input;
            if (!Set.of("INTEGER", "BIGINT", "NUMERIC").contains(input))
                throw new SqlCandidateException(Reason.HAVING);
            return name.equals("SUM") && input.equals("INTEGER") ? "BIGINT" : "NUMERIC";
        }

        boolean isEntityKey(Field field) {
            return access.primaryKey(field.table()).filter(field.name()::equals).isPresent()
                    || access.joins().stream().anyMatch(link ->
                            link.source().equals(field.table()) && link.sourceColumn().equals(field.name()));
        }

        String projection(Expression expr) {
            if (expr instanceof Column) return field(expr).sql();
            if (expr instanceof AllColumns) throw new SqlCandidateException(Reason.FIELD);
            if (expr instanceof Function fn) {
                String name = fn.getName().toUpperCase(Locale.ROOT);
                if (!Set.of("COUNT", "SUM", "AVG", "MIN", "MAX").contains(name))
                    throw new SqlCandidateException(Reason.GRAMMAR);
                if (name.equals("COUNT") && fn.toString().equalsIgnoreCase("COUNT(*)"))
                    return "COUNT(*)";
                if (fn.getParameters().size() != 1) throw new SqlCandidateException(Reason.GRAMMAR);
                var argument = field(fn.getParameters().get(0));
                if (fn.isDistinct()) {
                    if (!name.equals("COUNT") || !isEntityKey(argument))
                        throw new SqlCandidateException(Reason.DISTINCT);
                    return "COUNT(DISTINCT " + argument.sql() + ")";
                }
                return name + "(" + argument.sql() + ")";
            }
            if (expr instanceof Division) {
                if (!access.percentage() || !StudentPercentage.supported(
                        access.columns().getOrDefault(StudentPercentage.TABLE, Map.of())))
                    throw new SqlCandidateException(Reason.METRIC);
                String qualifier =
                        tables.entrySet().stream()
                                .filter(e -> e.getValue().equals(StudentPercentage.TABLE))
                                .findFirst()
                                .orElseThrow(() -> new SqlCandidateException(Reason.METRIC))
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
                throw new SqlCandidateException(Reason.METRIC);
            }
            throw new SqlCandidateException(Reason.GRAMMAR);
        }

        String compact(String sql) {
            return sql.toLowerCase(Locale.ROOT)
                    .replaceAll("\\s+", " ")
                    .replaceAll("\\s*([(),.*/=<>])\\s*", "$1");
        }

        void verify(PlainSelect select) {
            simpleProjection = select.getJoins() == null
                    && select.getSelectItems().stream().allMatch(item -> item.getAlias() == null);
            StringBuilder from = new StringBuilder(" FROM " + table(select.getFromItem()));
            if (select.getJoins() != null) for (var j : select.getJoins()) from.append(join(j));
            var items = new StringJoiner(", ");
            for (var item : select.getSelectItems()) {
                items.add(projection(item.getExpression()) + alias(item.getAlias()));
                if (item.getAlias() != null && !labels.add(item.getAlias().getName()))
                    throw new SqlCandidateException(Reason.GRAMMAR);
            }
            var expected = new StringBuilder("SELECT " + items).append(from);
            if (select.getWhere() != null)
                expected.append(" WHERE ").append(condition(select.getWhere(), true));
            if (select.getGroupBy() != null) {
                var group = new StringJoiner(", ");
                for (var e : select.getGroupBy().getGroupByExpressions()) group.add(field(e).sql());
                expected.append(" GROUP BY ").append(group);
            }
            if (select.getHaving() != null) {
                if (select.getGroupBy() == null) throw new SqlCandidateException(Reason.HAVING);
                expected.append(" HAVING ").append(having(select.getHaving()));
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
                if (literals != null) {
                    if (!(limit instanceof LongValue)) throw new SqlCandidateException(Reason.BINDING);
                    select.getLimit().setRowCount(literals.bind(limit, "INTEGER", "limit"));
                }
                String value =
                        limit instanceof LongValue ? limit.toString() : parameter(limit, "INTEGER");
                int n =
                        Integer.parseInt(
                                value.startsWith(":")
                                        ? query.values().get(value.substring(1)).toString()
                                        : value);
                if (n < 1 || n > 1000) throw new SqlCandidateException(Reason.GRAMMAR);
                expected.append(" LIMIT ").append(value);
            }
            if (!slots.equals(query.values().keySet()))
                throw new SqlCandidateException(Reason.BINDING);
            if (!compact(query.sql()).equals(compact(expected.toString())))
                throw new SqlCandidateException(Reason.GRAMMAR);
        }
    }
}
