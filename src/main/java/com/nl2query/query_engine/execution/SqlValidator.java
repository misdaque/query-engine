package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.common.JoinIssue;
import com.nl2query.query_engine.common.BindingIssue.Clause;
import com.nl2query.query_engine.common.BindingIssue.Kind;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.*;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.*;
import net.sf.jsqlparser.statement.select.*;
import net.sf.jsqlparser.util.TablesNamesFinder;

import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.config.QueryEngineProperties.SqlBudget;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Parses generated and cached SQL with JSqlParser and accepts a single supported SELECT. It
 * checks tables, columns, joins, expressions, and parameters against the current access rules
 * before issuing a ValidatedQuery.
 */
@Component
public class SqlValidator {
    private final SqlBudget budget;

    public SqlValidator() {
        this(SqlBudget.DEFAULT);
    }

    @Autowired
    public SqlValidator(QueryEngineProperties properties) {
        this(properties.execution().sql());
    }

    SqlValidator(SqlBudget budget) {
        this.budget = budget;
    }

    public String generationQuestion(String question, Access access) {
        var plan = StagedQuery.requested(question);
        return plan == null ? question : plan.inputQuestion(question, access);
    }

    public String stageInstructions(String question) {
        var plan = StagedQuery.requested(question);
        return plan == null ? "" : plan.instructions(question);
    }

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
        final Set<String> enumParameters;
        private final Set<Repair> repairs;
        final StagedQuery stage;
        final Map<Join, List<SchemaLink>> relationships;

        public boolean staged() { return stage != null; }

        private ValidatedQuery(ValidatedQuery base, StagedQuery stage) {
            this.stage = stage;
            relationships = base.relationships;
            query = stage.compile(base);
            select = base.select;
            resolved = base.resolved;
            access = base.access;
            tables = base.tables;
            enumParameters = base.enumParameters;
            repairs = base.repairs;
        }

        public boolean movedCountFilter() { return repairs.contains(Repair.COUNT_FILTER); }
        public boolean coverageRepaired() { return repairs.contains(Repair.COVERAGE); }
        public boolean completedEntityKey() { return repairs.contains(Repair.IDENTITY); }
        public boolean preservedZeroGroups() { return repairs.contains(Repair.ZERO_GROUPS); }

        // Returns the physical tables referenced by the validated statement.
        public Set<String> tables() { return tables; }

        // Captures the verified statement, bindings, and table access for execution.
        private ValidatedQuery(Check check, PlainSelect select, Set<Repair> repairs) {
            stage = null;
            relationships = Collections.unmodifiableMap(check.relationships);
            this.repairs = Set.copyOf(repairs);
            this.query = check.canonicalQuery();
            this.enumParameters = Set.copyOf(check.enumParameters);
            this.select = select;
            this.resolved = Collections.unmodifiableMap(check.resolved);
            this.access = check.access;
            this.tables = Set.copyOf(check.referencedTables);
        }

        // Returns the immutable query and bindings to the execution package.
        public ParameterizedQuery query() {
            return query;
        }
    }

    private enum Repair { COVERAGE, IDENTITY, ZERO_GROUPS, COUNT_FILTER }

    // Rebuild using live access so changed keys or relationship paths cannot silently
    // substitute a different query between generation and execution.
    public ValidatedQuery validatePlan(AnalyticalPlan plan, ParameterizedQuery query, Access access, String question) {
        plan.verifyCutoff(query, question);
        if (!plan.sql(access).equals(query.sql())) throw SqlCandidateException.link(JoinIssue.Kind.PLAN_CHANGED, 0, null);
        var expected = StagedQuery.requested(question);
        var stage = plan.stage();
        if (expected != null && !expected.equals(stage)) throw new SqlCandidateException(Reason.GROUPING);
        if (stage == null) return validateForQuestion(query, access, question);
        return staged(validate(query, access), stage);
    }

    // Only an approved exact match may supply a canonical stage without a generation plan.
    public ValidatedQuery validateExactMatch(ParameterizedQuery query, Access access, String question) {
        if (query.sql().startsWith(StagedQuery.PREFIX) && StagedQuery.requested(question) == null)
            return validate(query, access);
        return validateForQuestion(query, access, question);
    }

    // Reparse every edit under the same access, with further repairs disabled.
    public ValidatedQuery validateForQuestion(ParameterizedQuery query, Access access, String question) {
        var plan = StagedQuery.requested(question);
        if (query.sql().startsWith(StagedQuery.PREFIX)) {
            var checked = validate(query, access);
            if (!checked.stage.equals(plan)) throw new SqlCandidateException(Reason.GRAMMAR);
            return checked;
        }
        var base = validateBase(query, access, question, plan == null);
        // Staged inputs have a fixed layout. Their outer SELECT exposes the entity key.
        if (plan != null) return staged(base, plan);
        if (!EntityGrouping.projectGroupedKeys(base)) return base;
        var repairs = EnumSet.noneOf(Repair.class);
        repairs.addAll(base.repairs);
        repairs.add(Repair.IDENTITY);
        var original = base.query();
        return validate(new ParameterizedQuery(base.select.toString(), original.values(), original.types()),
                access, null, repairs);
    }

    private ValidatedQuery validateBase(ParameterizedQuery query, Access access, String question, boolean completeIdentity) {
        var repairs = EnumSet.noneOf(Repair.class);
        var checked = validate(query, access, question, repairs);
        if (ZeroGroupFilter.move(checked, question)) repairs.add(Repair.ZERO_GROUPS);
        List<Column> missing = completeIdentity ? EntityGrouping.missingKeys(checked, question) : List.of();
        if (!missing.isEmpty()) repairs.add(Repair.IDENTITY);
        if (checked.repairs.equals(repairs)) return checked;
        missing.forEach(checked.select.getGroupBy()::addGroupByExpression);
        return validate(new ParameterizedQuery(checked.select.toString(), query.values(), query.types()),
                access, null, repairs);
    }

    // The fixed outer SQL contributes to statement length, but is never parsed as model input.
    private ValidatedQuery staged(ValidatedQuery base, StagedQuery stage) {
        var result = new ValidatedQuery(base, stage);
        checkLength(result.query().sql());
        return result;
    }

    // Table discovery narrows metadata reads for stored SQL. The normal parser and
    // access checks still verify the entire statement before it can be used.
    public Set<String> tablesForStoredQuery(ParameterizedQuery query) {
        checkLength(query.sql());
        var input = query.sql().startsWith(StagedQuery.PREFIX) ? StagedQuery.unpack(query).input() : query;
        checkTemplateSyntax(input.sql());
        try {
            return TablesNamesFinder.findTables(input.sql());
        } catch (JSQLParserException | RuntimeException e) {
            throw new SqlCandidateException(Reason.GRAMMAR);
        }
    }

    public ValidatedQuery validate(ParameterizedQuery query, Access access) {
        if (query.sql().startsWith(StagedQuery.PREFIX)) {
            var stored = StagedQuery.unpack(query);
            var base = validate(stored.input(), access, null, Set.of());
            var checked = staged(base, stored.plan());
            if (!checked.query().sql().equals(query.sql())) throw new SqlCandidateException(Reason.GRAMMAR);
            return checked;
        }
        return validate(query, access, null, Set.of());
    }

    private ValidatedQuery validate(ParameterizedQuery query, Access access, String question,
            Set<Repair> repairs) {
        String sql = query.sql();
        checkTemplateSyntax(sql);
        try {
            var select = parseSelect(sql);
            if (question != null && normalizeCountJoin(select, query)) {
                repairs.add(Repair.COUNT_FILTER);
                return validate(new ParameterizedQuery(select.toString(), query.values(), query.types()),
                        access, null, repairs);
            }
            var check = new Check(access, query, null);
            check.verify(select);
            if (!check.coverageJoins.isEmpty()) {
                if (question == null || check.coverageJoins.size() != 1
                        || !CoverageJoin.canPreserveParent(question, select, check.coverageJoins.getFirst(),
                                check.resolved, access))
                    throw new SqlCandidateException(Reason.COVERAGE);
                var join = check.coverageJoins.getFirst();
                join.setInner(false);
                join.setLeft(true);
                repairs.add(Repair.COVERAGE);
                return validate(new ParameterizedQuery(select.toString(), query.values(), query.types()),
                        access, null, repairs);
            }
            return new ValidatedQuery(check, select, repairs);
        } catch (ApiException e) {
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
            if (normalizeCountJoin(select, original))
                return parameterize(new ParameterizedQuery(select.toString(), original.values(), original.types()), access);
            var bindings = new LiteralBindings(original);
            new Check(access, original, bindings).verify(select);
            return bindings.query(select);
        } catch (ParameterizedQuery.InvalidBinding e) {
            throw new SqlCandidateException(Reason.BINDING).withBindingIssue(e.issue);
        } catch (SqlCandidateException e) {
            throw e;
        } catch (ApiException e) {
            throw new SqlCandidateException(Reason.BINDING);
        } catch (Exception e) {
            throw new SqlCandidateException(Reason.GRAMMAR);
        }
    }

    private static boolean normalizeCountJoin(PlainSelect select, ParameterizedQuery original) {
        if (select.getHaving() == null || select.getJoins() == null || original.sql().contains("'")) return false;
        // Reject parser omissions before rewriting, then reparse under the full grammar.
        return Check.compact(original.sql()).equals(Check.compact(select.toString()))
                && CountJoin.moveNullTest(select, original);
    }

    private void checkLength(String sql) {
        if (sql.length() > budget.maxChars()) throw new SqlCandidateException(Reason.GRAMMAR);
    }

    private void checkBudget(String sql) {
        checkLength(sql);
        if (sql.chars().filter(c -> c == '(').count() > budget.maxParentheses()
                || sql.split("\\s+").length > budget.maxTokens())
            throw new SqlCandidateException(Reason.GRAMMAR);
    }

    // Checks the allowed characters and input limits for a parameterized template.
    private void checkTemplateSyntax(String sql) {
        if (sql.contains("'")) throw new SqlCandidateException(Reason.LITERAL);
        checkBudget(sql);
        if (sql.contains("--")
                || !sql.matches("[-+a-zA-Z0-9_.,:()*/=<>! \\n\\r\\t]+")
                || sql.contains("/*")
                || sql.contains("*/")) throw new SqlCandidateException(Reason.GRAMMAR);
    }

    // Checks raw model SQL before parsing and binding its literals.
    private void checkRawSyntax(String sql) {
        checkBudget(sql);
        if (!sql.regionMatches(true, 0, "SELECT", 0, 6)
                || sql.contains("/*") || sql.contains("*/") || sql.contains("--")
                || sql.contains("\\") || sql.contains("$") || sql.contains("\u0000"))
            throw new SqlCandidateException(Reason.GRAMMAR);
    }

    // Parses exactly one plain SELECT statement.
    private static PlainSelect parseSelect(String sql) throws JSQLParserException {
        var statements = CCJSqlParserUtil.parseStatements(sql);
        if (statements.size() != 1 || !(statements.get(0) instanceof PlainSelect select))
            throw new SqlCandidateException(Reason.GRAMMAR);
        return select;
    }

    static List<EqualsTo> joinTerms(Join join) {
        if (join.getOnExpressions().size() != 1) throw new SqlCandidateException(Reason.LINK);
        var terms = new ArrayList<EqualsTo>();
        var on = join.getOnExpressions().iterator().next();
        while (on instanceof AndExpression and && and.getRightExpression() instanceof EqualsTo eq) {
            terms.add(eq);
            on = and.getLeftExpression();
        }
        if (!(on instanceof EqualsTo eq)) throw new SqlCandidateException(Reason.LINK);
        terms.add(eq);
        return terms.reversed();
    }

    /**
     * Tracks table aliases, output labels, and parameter names for one statement. Reconstructing
     * the supported SQL exposes any unhandled clauses or extra tokens.
     */
    static final class Check {
        final AggregateExpressions expressions;
        final Access access;
        final ParameterizedQuery query;
        final Set<String> referencedTables = new HashSet<>();
        final Map<String, String> tables = new HashMap<>();
        final Set<String> aliases = new HashSet<>();
        final Map<Join, List<SchemaLink>> relationships = new IdentityHashMap<>();
        final Map<Set<String>, Join> innerEqualities = new HashMap<>();
        final List<Join> coverageJoins = new ArrayList<>();
        final Map<Column, String> resolved = new IdentityHashMap<>();
        final Set<String> slots = new HashSet<>(), labels = new HashSet<>();

        record StringUse(Field field, boolean equality) {}
        final Map<String, List<StringUse>> stringUses = new HashMap<>();
        final Set<String> enumParameters = new HashSet<>();

        // Resolve only after all syntax, access, join and binding checks pass.
        ParameterizedQuery canonicalQuery() {
            var values = new HashMap<>(query.values());
            stringUses.forEach((name, uses) -> {
                String input = (String) query.values().get(name);
                var resolutions = new HashSet<String>();
                for (var use : uses) {
                    var field = use.field();
                    var domain = access.categories().get(field.table() + "." + field.name());
                    if (domain == null || (!domain.nativeEnum() && !use.equality())) {
                        resolutions.add(input);
                        continue;
                    }
                    if (domain.nativeEnum()) enumParameters.add(name);
                    resolutions.add(domain.resolve(input).orElseThrow(() -> new ApiException(
                            422, "CLARIFICATION_REQUIRED", "CATEGORY_VALUE",
                            "Which exact value should I use for " + access.label(field.table() + "." + field.name()) + "?")));
                }
                if (resolutions.size() != 1)
                    throw new SqlCandidateException(Reason.BINDING).withBindingIssue(
                            BindingIssue.declaration(Kind.CONFLICTING_USES, name, "VARCHAR"));
                values.put(name, resolutions.iterator().next());
            });
            return values.equals(query.values()) ? query : new ParameterizedQuery(query.sql(), values, query.types());
        }

        void trackValue(BinaryExpression comparison, Field field, String type) {
            if (literals == null && type.equals("VARCHAR")
                    && comparison.getRightExpression() instanceof JdbcNamedParameter param)
                stringUses.computeIfAbsent(param.getName(), ignored -> new ArrayList<>()).add(
                        new StringUse(field, Set.of("=", "<>").contains(comparison.getStringExpression())));
        }

        final LiteralBindings literals;
        boolean simpleProjection;

        // Starts statement validation with an optional raw-literal binding collector.
        Check(Access access, ParameterizedQuery query, LiteralBindings literals) {
            expressions = new AggregateExpressions(this);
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

        // Match the complete ON clause to one approved constraint, in either operand order.
        String join(Join join) {
            String declaration = table(join.getFromItem());
            String right = ((Table) join.getFromItem()).getFullyQualifiedName();
            var pairs = new HashSet<Set<String>>();
            var sql = new StringJoiner(" AND ");
            List<EqualsTo> terms;
            try {
                terms = joinTerms(join);
            } catch (SqlCandidateException invalid) {
                throw joinFailure(join, JoinIssue.Kind.ON_PREDICATE);
            }
            for (var eq : terms) {
                if (!(eq.getLeftExpression() instanceof Column) || !(eq.getRightExpression() instanceof Column))
                    throw joinFailure(join, JoinIssue.Kind.ON_PREDICATE);
                var a = field(eq.getLeftExpression());
                var b = field(eq.getRightExpression());
                if (a.table().equals(right) == b.table().equals(right)
                        || !pairs.add(Set.of(a.table() + "." + a.name(), b.table() + "." + b.name())))
                    throw joinFailure(join, JoinIssue.Kind.INVALID_ENDPOINT);
                sql.add(a.sql() + " = " + b.sql());
            }
            var matches = access.joins().stream()
                    .filter(link -> link.source().equals(right) || link.target().equals(right))
                    .filter(link -> link.columns().size() == pairs.size() && link.equalities().equals(pairs))
                    .distinct().toList();
            if (matches.isEmpty()) {
                var kind = JoinIssue.Kind.NO_DIRECT_LINK;
                var endpoints = new HashSet<String>();
                for (var pair : pairs) for (String field : pair)
                    endpoints.add(field.substring(0, field.lastIndexOf('.')));
                for (var link : access.joins()) {
                    if (!endpoints.contains(link.source()) || !endpoints.contains(link.target())) continue;
                    kind = JoinIssue.Kind.KEY_MISMATCH;
                    if (link.equalities().containsAll(pairs)) {
                        kind = JoinIssue.Kind.PARTIAL_KEY;
                        break;
                    }
                }
                throw joinFailure(join, kind);
            }
            relationships.put(join, matches);
            if (!join.isLeft() && pairs.size() == 1) innerEqualities.put(pairs.iterator().next(), join);
            String kind = join.isLeft() ? " LEFT" : join.isInner() ? " INNER" : "";
            return kind + " JOIN " + declaration + " ON " + sql;
        }

        private SqlCandidateException joinFailure(Join join, JoinIssue.Kind kind) {
            String shape = compact(join.getOnExpressions().toString());
            var aliases = java.util.regex.Pattern.compile("(?<![a-z0-9_.])([a-z_][a-z0-9_]*)\\.").matcher(shape);
            shape = aliases.replaceAll(m -> tables.getOrDefault(m.group(1), m.group(1)) + ".");
            return SqlCandidateException.link(kind, relationships.size() + 1,
                    join.isLeft() + ":" + ((Table) join.getFromItem()).getFullyQualifiedName() + ":" + shape);
        }

        // Requires an approved relationship between two resolved fields.
        void requireLink(Field a, Field b) {
            if (a.table().equals(b.table()) || access.joins().stream().noneMatch(link ->
                    link.matches(a.table(), a.name(), b.table(), b.name())
                            || link.matches(b.table(), b.name(), a.table(), a.name())))
                throw SqlCandidateException.link(JoinIssue.Kind.LOOKUP_KEY, 0, a.table() + "." + a.name() + "=" + b.table() + "." + b.name());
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
            // A lookup must still contain a parameterized filter after literal normalization.
            if (literals == null && inner.slots.isEmpty()) throw new SqlCandidateException(Reason.LOOKUP);
            referencedTables.addAll(inner.referencedTables);
            slots.addAll(inner.slots);
            inner.stringUses.forEach((name, uses) ->
                    stringUses.computeIfAbsent(name, ignored -> new ArrayList<>()).addAll(uses));
            resolved.putAll(inner.resolved);
            return outer.sql() + operator + "(SELECT " + key.sql() + " FROM " + table
                    + " WHERE " + filter + ")";
        }

        // Validates a named parameter against the expected SQL type.
        String parameter(Expression expression, String type, Clause clause, String aggregate) {
            if (!(expression instanceof JdbcNamedParameter param))
                throw bindingFailure(Kind.EXPECTED_VALUE, clause, null, aggregate, type);
            String name = identifier(param.getName());
            if (!query.types().containsKey(name))
                throw bindingFailure(Kind.MISSING_PARAMETER, clause, name, aggregate, type);
            if (!type.equals(query.types().get(name)))
                throw bindingFailure(Kind.TYPE_MISMATCH, clause, name, aggregate, type);
            slots.add(name);
            return ":" + name;
        }

        SqlCandidateException bindingFailure(Kind kind, Clause clause, String name, String aggregate, String type) {
            return new SqlCandidateException(Reason.BINDING).withBindingIssue(new BindingIssue(
                    kind, clause, name, aggregate, type, name == null ? null : query.types().get(name)));
        }

        // Validates or binds the right-hand value of a comparison.
        String comparisonValue(BinaryExpression comparison, String type, String name, String aggregate, Clause clause) {
            var value = comparison.getRightExpression();
            if (literals == null || value instanceof JdbcNamedParameter)
                return parameter(value, type, clause, aggregate);
            try {
                Expression literal = value;
                if (type.equals("DATE") && value instanceof DateTimeLiteralExpression date
                        && date.getType() == DateTimeLiteralExpression.DateTime.DATE
                        && date.getValue().matches("'[0-9]{4}-[0-9]{2}-[0-9]{2}'"))
                    literal = new StringValue(date.getValue());
                comparison.setRightExpression(literals.bind(literal, type, name, clause, aggregate));
            } catch (SqlCandidateException failure) {
                throw failure.withBindingIssue(new BindingIssue(Kind.EXPECTED_VALUE, clause, null, aggregate, type, null));
            }
            // Reconstruct the input for the grammar comparison, never for JDBC.
            return value.toString();
        }

        // Validates the operator and operands of a comparison.
        BinaryExpression comparison(Expression expr, Reason failure) {
            if (!(expr instanceof BinaryExpression comparison)
                    || !Set.of("=", "<>", "<", "<=", ">", ">=")
                            .contains(comparison.getStringExpression())) throw new SqlCandidateException(failure);
            if (failure == Reason.HAVING
                    && (AggregateExpressions.extended(comparison.getLeftExpression())
                        || AggregateExpressions.extended(comparison.getRightExpression()))) return comparison;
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
            return condition(expr, allowLookup, Clause.WHERE);
        }

        String condition(Expression expr, boolean allowLookup, Clause clause) {
            if (expr instanceof AndExpression and)
                return condition(and.getLeftExpression(), allowLookup, clause)
                        + " AND "
                        + condition(and.getRightExpression(), allowLookup, clause);
            if (expr instanceof IsNullExpression test) {
                return field(test.getLeftExpression()).sql() + (test.isNot() ? " IS NOT NULL" : " IS NULL");
            }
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
            String type = fieldType(c);
            // Lookup predicates retain their narrower literal grammar.
            if (!allowLookup && clause == Clause.WHERE
                    && comparison.getRightExpression() instanceof DateTimeLiteralExpression)
                throw bindingFailure(Kind.EXPECTED_VALUE, clause, c.name(), null, type);
            trackValue(comparison, c, type);
            return c.sql() + " " + comparison.getStringExpression() + " "
                    + comparisonValue(comparison, type, c.name(), null, clause);
        }

        // Maps a catalog column type to the corresponding parameter type.
        String fieldType(Field c) {
            var domain = access.categories().get(c.table() + "." + c.name());
            if (domain != null && domain.nativeEnum()) return "VARCHAR";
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
            var rhs = comparison.getRightExpression();
            if (AggregateExpressions.extended(left) || AggregateExpressions.extended(rhs)) {
                var measure = expressions.measure(left);
                String prefix = measure.sql() + " " + comparison.getStringExpression() + " ";
                if (rhs instanceof Function || AggregateExpressions.extended(rhs))
                    return prefix + expressions.measure(rhs).sql();
                return prefix + comparisonValue(comparison, measure.type(), "threshold", measure.operation(), Clause.HAVING);
            }
            if (!(left instanceof Function fn))
                throw new SqlCandidateException(Reason.HAVING);
            String aggregate = projection(left);
            String type = aggregateType(fn);
            String prefix = aggregate + " " + comparison.getStringExpression() + " ";
            if (comparison.getRightExpression() instanceof Function other) {
                String right = projection(other);
                if (!compatibleAggregates(fn, type, other, aggregateType(other)))
                    throw new SqlCandidateException(Reason.HAVING);
                // An inner join already makes its two endpoints equal on every row.
                // Comparing their distinct counts cannot detect missing matches.
                if (comparison instanceof EqualsTo && fn.isDistinct() && other.isDistinct()) {
                    String first = resolved.get(fn.getParameters().get(0));
                    String second = resolved.get(other.getParameters().get(0));
                    if (!first.equals(second)) {
                        var join = innerEqualities.get(Set.of(first, second));
                        if (join != null) coverageJoins.add(join);
                    }
                }
                return prefix + right;
            }
            if (type.equals("VARCHAR")) trackValue(comparison, field(fn.getParameters().get(0)), type);
            return prefix + comparisonValue(comparison, type, "threshold", fn.getName().toUpperCase(Locale.ROOT), Clause.HAVING);
        }

        static final Set<String> NUMERIC_TYPES = Set.of("INTEGER", "BIGINT", "NUMERIC");

        // Numeric promotion applies only between computed results, never to a supplied binding.
        boolean compatibleAggregates(Function left, String a, Function right, String b) {
            if (NUMERIC_TYPES.contains(a)) return NUMERIC_TYPES.contains(b);
            if (!a.equals(b)) return false;
            if (!a.equals("VARCHAR")) return true;
            // Enum labels bind as strings but distinct PostgreSQL enum types are not interchangeable.
            var x = resolved.get(left.getParameters().get(0));
            var y = resolved.get(right.getParameters().get(0));
            return x.equals(y) || (!isEnum(x) && !isEnum(y));
        }

        boolean isEnum(String column) {
            var domain = access.categories().get(column);
            return domain != null && domain.nativeEnum();
        }

        // Determines the expected parameter type for an aggregate comparison.
        String aggregateType(Function fn) {
            String name = fn.getName().toUpperCase(Locale.ROOT);
            if (name.equals("COUNT")) return "BIGINT";
            return aggregateType(name, field(fn.getParameters().get(0)));
        }

        String aggregateType(String name, Field argument) {
            String input = fieldType(argument);
            if ((name.equals("MIN") || name.equals("MAX")) && !Set.of("BOOLEAN", "UUID").contains(input))
                return input;
            if (!NUMERIC_TYPES.contains(input))
                throw new SqlCandidateException(Reason.HAVING);
            return name.equals("SUM") && input.equals("INTEGER") ? "BIGINT" : "NUMERIC";
        }

        // Checks whether a column identifies an entity or references one.
        boolean isEntityKey(Field field) {
            return access.primaryKey(field.table()).filter(field.name()::equals).isPresent()
                    || access.joins().stream().anyMatch(link ->
                            link.columns().size() == 1 && link.source().equals(field.table())
                                    && link.columns().getFirst().sourceColumn().equals(field.name()));
        }

        // Validates a projected column or supported aggregate expression.
        String projection(Expression expr) {
            if (AggregateExpressions.extended(expr)) return expressions.measure(expr).sql();
            rejectArithmetic(expr);
            if (expr instanceof Column) {
                var column = field(expr);
                expressions.recordColumn(column);
                return column.sql();
            }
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
        static String compact(String sql) {
            return sql.toLowerCase(Locale.ROOT)
                    .replaceAll("\\s+", " ")
                    .replaceAll("\\s*([-+(),.*/=<>])\\s*", "$1");
        }

        // Checks the supported clauses in order and verifies the reconstructed SQL and bindings.
        void verify(PlainSelect select) {
            simpleProjection = select.getJoins() == null
                    && select.getSelectItems().stream().allMatch(item -> item.getAlias() == null);
            String from = fromClause(select);
            boolean distinct = select.getDistinct() != null;
            // Rebuild only plain DISTINCT. Any DISTINCT ON clause fails the full SQL comparison.
            var expected = new StringBuilder(distinct ? "SELECT DISTINCT " : "SELECT ");
            Set<String> distinctOrderKeys = distinct && select.getOrderByElements() != null ? new HashSet<>() : null;
            expected.append(selectItems(select, distinctOrderKeys)).append(from);
            if (select.getWhere() != null)
                expected.append(" WHERE ").append(condition(select.getWhere(), true));
            appendGrouping(select, expected);
            if (select.getOrderByElements() != null)
                expected.append(" ORDER BY ").append(orderBy(select.getOrderByElements(), distinctOrderKeys));
            var grouped = new HashSet<String>();
            if (select.getGroupBy() != null)
                select.getGroupBy().getGroupByExpressions().forEach(e -> grouped.add(resolved.get(e)));
            expressions.verifyGrouping(grouped);
            if (select.getLimit() != null)
                expected.append(" LIMIT ").append(limitValue(select.getLimit()));
            if (!slots.equals(query.values().keySet())) {
                String unused = query.values().keySet().stream().filter(key -> !slots.contains(key))
                        .sorted().findFirst().orElseThrow();
                throw bindingFailure(Kind.UNUSED_PARAMETER, Clause.PARAMETERS, unused, null, null);
            }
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
        private String selectItems(PlainSelect select, Set<String> distinctOrderKeys) {
            var items = new StringJoiner(", ");
            for (var item : select.getSelectItems()) {
                var expr = item.getExpression();
                String value = projection(expr);
                items.add(value + alias(item.getAlias()));
                if (distinctOrderKeys != null) distinctOrderKeys.add(resolved.getOrDefault(expr, value));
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
        private String orderBy(List<OrderByElement> ordering, Set<String> distinctOrderKeys) {
            var order = new StringJoiner(", ");
            for (var o : ordering) {
                var e = o.getExpression();
                boolean outputAlias = labels.contains(e.toString());
                String value = outputAlias ? e.toString() : projection(e);
                if (distinctOrderKeys != null && !outputAlias && !distinctOrderKeys.contains(resolved.getOrDefault(e, value)))
                    throw new SqlCandidateException(Reason.GRAMMAR);
                order.add(value + (o.isAscDescPresent() ? (o.isAsc() ? " ASC" : " DESC") : ""));
            }
            return order.toString();
        }

        // Validates the limit and binds a raw literal when parameterizing model output.
        private String limitValue(Limit clause) {
            var limit = clause.getRowCount();
            if (literals != null && !(limit instanceof JdbcNamedParameter)) {
                if (!(limit instanceof LongValue))
                    throw bindingFailure(Kind.EXPECTED_VALUE, Clause.LIMIT, null, null, "INTEGER");
                clause.setRowCount(literals.bind(limit, "INTEGER", "limit", Clause.LIMIT, null));
            }
            String value =
                    limit instanceof LongValue ? limit.toString() : parameter(limit, "INTEGER", Clause.LIMIT, null);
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
