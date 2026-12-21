package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.*;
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
        private final Set<String> tables;

        // Returns the physical tables referenced by the validated statement.
        public Set<String> tables() { return tables; }

        // Captures the verified statement, bindings, and table access for execution.
        private ValidatedQuery(Check check, PlainSelect select) {
            this.query = check.query;
            this.select = select;
            this.resolved = Collections.unmodifiableMap(check.resolved);
            this.access = check.access;
            this.tables = Set.copyOf(check.referencedTables);
        }

        // Returns the immutable query and bindings to the execution package.
        ParameterizedQuery query() {
            return query;
        }
    }

    // Parses and validates a parameterized SELECT against the supplied access.
    public ValidatedQuery validate(ParameterizedQuery query, Access access) {
        String sql = query.sql();
        checkTemplateSyntax(sql);
        try {
            var select = parseSelect(sql);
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
            return parameterize(new ParameterizedQuery(raw, Map.of(), Map.of()), access);
        } catch (SqlCandidateException e) {
            throw e;
        } catch (ApiException e) {
            throw new SqlCandidateException(Reason.BINDING);
        }
    }

    public ParameterizedQuery parameterize(ParameterizedQuery original, Access access) {
        try {
            String sql = original.sql();
            checkRawSyntax(sql);
            var select = parseSelect(sql);
            var bindings = new LiteralBindings(original);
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

    // Checks the allowed characters and input limits for a parameterized template.
    private static void checkTemplateSyntax(String sql) {
        if (sql.contains("'")) throw new SqlCandidateException(Reason.LITERAL);
        if (!sql.matches("[a-zA-Z0-9_.,:()*/=<>! \\n\\r\\t]+")
                || sql.contains("/*")
                || sql.contains("*/")
                || sql.chars().filter(c -> c == '(').count() > 24
                || sql.split("\\s+").length > 300) throw new SqlCandidateException(Reason.GRAMMAR);
    }

    // Checks raw model SQL before parsing and binding its literals.
    private static void checkRawSyntax(String sql) {
        if (!sql.regionMatches(true, 0, "SELECT", 0, 6)
                || sql.contains("/*") || sql.contains("*/") || sql.contains("--")
                || sql.contains("\\") || sql.contains("$") || sql.contains("\u0000")
                || sql.chars().filter(c -> c == '(').count() > 24
                || sql.split("\\s+").length > 300)
            throw new SqlCandidateException(Reason.GRAMMAR);
    }

    // Parses exactly one plain SELECT statement.
    private static PlainSelect parseSelect(String sql) throws JSQLParserException {
        var statements = CCJSqlParserUtil.parseStatements(sql);
        if (statements.size() != 1 || !(statements.get(0) instanceof PlainSelect select))
            throw new SqlCandidateException(Reason.GRAMMAR);
        return select;
    }

    /**
     * Tracks table aliases, output labels, and parameter names for one statement. Reconstructing
     * the supported SQL exposes any unhandled clauses or extra tokens.
     */
    private static class Check {
        final Access access;
        final ParameterizedQuery query;
        final Set<String> referencedTables = new HashSet<>();
        final Map<String, String> tables = new HashMap<>();
        final Set<String> aliases = new HashSet<>();
        final Map<Column, String> resolved = new IdentityHashMap<>();
        final Set<String> slots = new HashSet<>(), labels = new HashSet<>();

        final LiteralBindings literals;
        boolean simpleProjection;

        // Starts statement validation with an optional raw-literal binding collector.
        Check(Access access, ParameterizedQuery query, LiteralBindings literals) {
            this.literals = literals;
            this.access = access;
            this.query = query;
        }

        // Checks and returns an identifier supported by the SQL grammar.
        String identifier(String name) {
            if (name == null || !name.matches("[a-z_][a-z0-9_]{0,62}")) throw new SqlCandidateException(Reason.GRAMMAR);
            return name;
        }

        // Reconstructs a validated alias with its original AS style.
        String alias(Alias alias) {
            return alias == null
                    ? ""
                    : (alias.isUseAs() ? " AS " : " ") + identifier(alias.getName());
        }

        // Registers a permitted source table and its alias.
        String table(FromItem item) {
            if (!(item instanceof Table t)) throw new SqlCandidateException(Reason.TABLE);
            String full = identifier(t.getSchemaName()) + "." + identifier(t.getName());
            String key = t.getAlias() == null ? t.getName() : identifier(t.getAlias().getName());
            if (!access.columns().containsKey(full)
                    || tables.containsValue(full)
                    || tables.put(key, full) != null) throw new SqlCandidateException(Reason.TABLE);
            if (t.getAlias() != null) aliases.add(key);
            referencedTables.add(full);
            return full + alias(t.getAlias());
        }

        /**
         * Associates a column expression with its resolved physical table and column name for
         * access and join checks.
         */
        record Field(String sql, String table, String name) {}

        // Resolves a column to one permitted table and records its physical name.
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
            // Preserve a verified schema qualifier when reconstructing the submitted SQL.
            // PostgreSQL hides the original table name when an alias is declared.
            if (prefix != null && col.getTable().getSchemaName() != null) {
                if (aliases.contains(prefix) || !table.equals(col.getTable().getFullyQualifiedName()))
                    throw new SqlCandidateException(Reason.FIELD);
                original = table + "." + name;
            }
            if (literals != null && prefix != null)
                literals.qualify(col, simpleProjection ? null : prefix);
            return new Field(original, table, name);
        }

        // Validates a join to a new table and reconstructs its SQL.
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

        // Requires an approved relationship between two resolved fields.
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
            referencedTables.addAll(inner.referencedTables);
            slots.addAll(inner.slots);
            resolved.putAll(inner.resolved);
            return outer.sql() + operator + "(SELECT " + key.sql() + " FROM " + table
                    + " WHERE " + filter + ")";
        }

        // Validates a named parameter against the expected SQL type.
        String parameter(Expression expression, String type) {
            if (!(expression instanceof JdbcNamedParameter param)) throw new SqlCandidateException(Reason.BINDING);
            String name = identifier(param.getName());
            if (!type.equals(query.types().get(name))) throw new SqlCandidateException(Reason.BINDING);
            slots.add(name);
            return ":" + name;
        }

        // Validates or binds the right-hand value of a comparison.
        String comparisonValue(BinaryExpression comparison, String type, String name) {
            var value = comparison.getRightExpression();
            if (literals == null || value instanceof JdbcNamedParameter) return parameter(value, type);
            comparison.setRightExpression(literals.bind(value, type, name));
            // Reconstruct the input for the grammar comparison, never for JDBC.
            return value.toString();
        }

        // Validates the operator and operands of a comparison.
        BinaryExpression comparison(Expression expr, Reason failure) {
            if (!(expr instanceof BinaryExpression comparison)
                    || !Set.of("=", "<>", "<", "<=", ">", ">=")
                            .contains(comparison.getStringExpression())) throw new SqlCandidateException(failure);
            rejectArithmetic(comparison.getLeftExpression());
            rejectArithmetic(comparison.getRightExpression());
            return comparison;
        }

        // Rejects inline arithmetic that the supported grammar cannot express.
        void rejectArithmetic(Expression expr) {
            if (expr instanceof Division || expr instanceof Multiplication
                    || expr instanceof Addition || expr instanceof Subtraction)
                throw new SqlCandidateException(Reason.CALCULATION);
        }

        // Validates filters and any related-record lookup allowed in the current scope.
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
            if (comparison.getLeftExpression() instanceof Function)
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

        // Maps a catalog column type to the corresponding parameter type.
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
            if (!(left instanceof Function fn))
                throw new SqlCandidateException(Reason.HAVING);
            String aggregate = projection(left);
            String type = aggregateType(fn);
            return aggregate + " " + comparison.getStringExpression() + " "
                    + comparisonValue(comparison, type, "threshold");
        }

        // Determines the expected parameter type for an aggregate comparison.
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

        // Checks whether a column identifies an entity or references one.
        boolean isEntityKey(Field field) {
            return access.primaryKey(field.table()).filter(field.name()::equals).isPresent()
                    || access.joins().stream().anyMatch(link ->
                            link.source().equals(field.table()) && link.sourceColumn().equals(field.name()));
        }

        // Validates a projected column or supported aggregate expression.
        String projection(Expression expr) {
            rejectArithmetic(expr);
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
            throw new SqlCandidateException(Reason.GRAMMAR);
        }

        // Normalizes case and whitespace for the reconstructed SQL comparison.
        String compact(String sql) {
            return sql.toLowerCase(Locale.ROOT)
                    .replaceAll("\\s+", " ")
                    .replaceAll("\\s*([(),.*/=<>])\\s*", "$1");
        }

        // Checks the supported clauses in order and verifies the reconstructed SQL and bindings.
        void verify(PlainSelect select) {
            simpleProjection = select.getJoins() == null
                    && select.getSelectItems().stream().allMatch(item -> item.getAlias() == null);
            String from = fromClause(select);
            var expected = new StringBuilder("SELECT ").append(selectItems(select)).append(from);
            if (select.getWhere() != null)
                expected.append(" WHERE ").append(condition(select.getWhere(), true));
            appendGrouping(select, expected);
            if (select.getOrderByElements() != null)
                expected.append(" ORDER BY ").append(orderBy(select.getOrderByElements()));
            if (select.getLimit() != null)
                expected.append(" LIMIT ").append(limitValue(select.getLimit()));
            if (!slots.equals(query.values().keySet()))
                throw new SqlCandidateException(Reason.BINDING);
            if (!compact(query.sql()).equals(compact(expected.toString())))
                throw new SqlCandidateException(Reason.GRAMMAR);
        }

        // Registers the source table and each joined table before resolving columns.
        private String fromClause(PlainSelect select) {
            StringBuilder from = new StringBuilder(" FROM " + table(select.getFromItem()));
            if (select.getJoins() != null) for (var j : select.getJoins()) from.append(join(j));
            return from.toString();
        }

        // Validates projections and records their unique output aliases.
        private String selectItems(PlainSelect select) {
            var items = new StringJoiner(", ");
            for (var item : select.getSelectItems()) {
                items.add(projection(item.getExpression()) + alias(item.getAlias()));
                if (item.getAlias() != null && !labels.add(item.getAlias().getName()))
                    throw new SqlCandidateException(Reason.GRAMMAR);
            }
            return items.toString();
        }

        // Adds GROUP BY and validates any dependent HAVING filter.
        private void appendGrouping(PlainSelect select, StringBuilder expected) {
            if (select.getGroupBy() != null) {
                var group = new StringJoiner(", ");
                for (var e : select.getGroupBy().getGroupByExpressions()) group.add(field(e).sql());
                expected.append(" GROUP BY ").append(group);
            }
            if (select.getHaving() != null) {
                if (select.getGroupBy() == null) throw new SqlCandidateException(Reason.HAVING);
                expected.append(" HAVING ").append(having(select.getHaving()));
            }
        }

        // Validates ordering by a projection or a known output alias.
        private String orderBy(List<OrderByElement> ordering) {
            var order = new StringJoiner(", ");
            for (var o : ordering) {
                var e = o.getExpression();
                String value = labels.contains(e.toString()) ? e.toString() : projection(e);
                order.add(value + (o.isAscDescPresent() ? (o.isAsc() ? " ASC" : " DESC") : ""));
            }
            return order.toString();
        }

        // Validates the limit and binds a raw literal when parameterizing model output.
        private String limitValue(Limit clause) {
            var limit = clause.getRowCount();
            if (literals != null && !(limit instanceof JdbcNamedParameter)) {
                if (!(limit instanceof LongValue)) throw new SqlCandidateException(Reason.BINDING);
                clause.setRowCount(literals.bind(limit, "INTEGER", "limit"));
            }
            String value =
                    limit instanceof LongValue ? limit.toString() : parameter(limit, "INTEGER");
            int n =
                    Integer.parseInt(
                            value.startsWith(":")
                                    ? query.values().get(value.substring(1)).toString()
                                    : value);
            if (n < 1 || n > 1000) throw new SqlCandidateException(Reason.GRAMMAR);
            return value;
        }
    }
}
