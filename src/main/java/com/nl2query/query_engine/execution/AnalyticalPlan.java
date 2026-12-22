package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.common.JoinIssue;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaLink;

import java.time.YearMonth;
import java.util.*;

/** One measure at a declared grain. All field references are physical catalog paths.
 * Compilation produces a candidate only. Execution still requires SqlValidator. */
public record AnalyticalPlan(Operation operation, List<String> dimensions, String entity,
        Aggregate aggregate, String measure, List<Filter> filters, YearMonth earlier, YearMonth later, Having having) {
    public enum Operation { GROUP, RANK, RANK_LOWEST, MONTHLY_RANK, MONTHLY_RANK_LOWEST, INCREASE, DECREASE }
    public enum Aggregate { COUNT, COUNT_DISTINCT, SUM, AVG, MIN, MAX }
    private static void checkParameter(String parameter) {
        if (parameter == null || !parameter.matches("[a-z][a-z0-9_]{0,49}")) throw invalid();
    }

    public record Filter(String field, String operator, String parameter) {
        public Filter {
            if (operator.equals("IS_NULL") || operator.equals("IS_NOT_NULL")) {
                if (parameter != null) throw invalid();
            } else {
                if (!Set.of("=", "<>", "<", "<=", ">", ">=").contains(operator)) throw invalid();
                checkParameter(parameter);
            }
        }

        String sql() {
            return field + " " + switch (operator) {
                case "IS_NULL" -> "IS NULL";
                case "IS_NOT_NULL" -> "IS NOT NULL";
                default -> operator + " :" + parameter;
            };
        }
    }

    public record Having(String operator, String parameter) {
        public Having {
            if (!Set.of(">", ">=").contains(operator)) throw invalid();
            checkParameter(parameter);
        }
    }

    // A positive child count excludes unmatched parents. Other cutoffs need ordinary SQL.
    void verifyCutoff(ParameterizedQuery query, String question) {
        if (having == null) {
            if (requiresCutoff(question)) throw new SqlCandidateException(Reason.HAVING);
            return;
        }
        if (!having.operator().equals(countOperator(question))) throw new SqlCandidateException(Reason.HAVING);
        Object value = query.values().get(having.parameter());
        if (!"BIGINT".equals(query.types().get(having.parameter())) || !(value instanceof Long threshold))
            throw new SqlCandidateException(Reason.BINDING);
        if (threshold < 0 || (threshold == 0 && having.operator().equals(">="))
                || (question.matches("(?is).*\\b(distinct|unique)\\b.*") && aggregate != Aggregate.COUNT_DISTINCT))
            throw new SqlCandidateException(Reason.HAVING);
    }

    private static final java.util.regex.Pattern CUTOFF = java.util.regex.Pattern.compile(
            "(?i)\\b(?:at least|at most|more than|fewer than|no less than|no more than)\\b|[<>]=?");

    public static boolean requiresCutoff(String question) {
        return CUTOFF.matcher(question).find();
    }

    // A single lower bound is representable. Other cutoffs stay on the existing SQL path.
    public static String countOperator(String question) {
        var match = CUTOFF.matcher(question);
        if (!match.find()) return null;
        String operator = switch (match.group().toLowerCase(Locale.ROOT)) {
            case "at least", "no less than", ">=" -> ">=";
            case "more than", ">" -> ">";
            default -> null;
        };
        return match.find() ? null : operator;
    }

    public AnalyticalPlan {
        if (having != null && (operation != Operation.GROUP || entity == null
                || (aggregate != Aggregate.COUNT && aggregate != Aggregate.COUNT_DISTINCT))) throw invalid();
        dimensions = List.copyOf(dimensions);
        filters = List.copyOf(filters);
        if (new HashSet<>(dimensions).size() != dimensions.size() || (entity != null && dimensions.contains(entity)))
            throw invalid();
        if (operation != Operation.GROUP && (dimensions.size() != 1 || entity == null)) throw invalid();
        if (operation == Operation.INCREASE || operation == Operation.DECREASE) {
            if (earlier == null || later == null || !earlier.isBefore(later) || earlier.getYear() < 1
                    || later.getYear() > 9999) throw invalid();
        } else if (earlier != null || later != null) throw invalid();
        if ((earlier != null || operation == Operation.MONTHLY_RANK || operation == Operation.MONTHLY_RANK_LOWEST)
                && aggregate != Aggregate.SUM && aggregate != Aggregate.COUNT) throw invalid();
    }

    private static SqlCandidateException invalid() { return new SqlCandidateException(Reason.FORMAT); }

    StagedQuery stage() {
        return switch (operation) {
            case GROUP -> null;
            case RANK -> new StagedQuery(StagedQuery.Operation.GROUP_MAX, null, null);
            case RANK_LOWEST -> new StagedQuery(StagedQuery.Operation.GROUP_MIN, null, null);
            case MONTHLY_RANK_LOWEST -> new StagedQuery(StagedQuery.Operation.MONTHLY_MIN, null, null);
            case MONTHLY_RANK -> new StagedQuery(StagedQuery.Operation.MONTHLY_MAX, null, null);
            case INCREASE, DECREASE -> new StagedQuery(operation == Operation.INCREASE
                    ? StagedQuery.Operation.INCREASE : StagedQuery.Operation.DECREASE,
                    earlier.atDay(1), later.atDay(1));
        };
    }

    private static String table(String field) { return field.substring(0, field.lastIndexOf('.')); }

    private static String type(Access access, String field) {
        if (!field.matches("[a-z_][a-z0-9_]{0,62}(?:[.][a-z_][a-z0-9_]{0,62}){2}"))
            throw new SqlCandidateException(Reason.FIELD);
        var columns = access.columns().get(table(field));
        if (columns == null) throw new SqlCandidateException(Reason.TABLE);
        String type = columns.get(field.substring(field.lastIndexOf('.') + 1));
        if (type == null) throw new SqlCandidateException(Reason.FIELD);
        return type;
    }

    public String sql(Access access) {
        String type = type(access, measure);
        String root = table(measure);
        if (having != null && aggregate == Aggregate.COUNT) {
            String field = measure.substring(root.length() + 1);
            if (access.primaryKey(root).filter(field::equals).isEmpty()
                    && !access.compositeKeys().getOrDefault(root, List.of()).contains(field))
                throw new SqlCandidateException(Reason.FIELD);
        }
        if (aggregate != Aggregate.COUNT && aggregate != Aggregate.COUNT_DISTINCT
                && !Set.of("int2", "int4", "int8", "numeric").contains(type))
            throw new SqlCandidateException(Reason.EXPRESSION);
        var projected = new LinkedHashSet<>(dimensions);
        if (entity != null) {
            type(access, entity);
            String owner = table(entity);
            var keys = access.primaryKey(owner).map(List::of).orElseGet(() -> access.compositeKeys().get(owner));
            if (keys == null || keys.isEmpty()) throw new SqlCandidateException(Reason.FIELD);
            for (var key : keys) projected.add(owner + "." + key);
            projected.add(entity);
        }
        var groups = new LinkedHashSet<>(projected);
        if (earlier != null) {
            groups.add(root + "." + access.primaryKey(root).orElseThrow(() -> new SqlCandidateException(Reason.FIELD)));
        }
        var tables = new LinkedHashSet<String>();
        for (var field : groups) tables.add(checkedTable(access, field));
        var where = new StringJoiner(" AND ");
        for (var filter : filters) {
            tables.add(checkedTable(access, filter.field()));
            where.add(filter.sql());
        }
        String expression = aggregate == Aggregate.COUNT_DISTINCT
                ? "COUNT(DISTINCT " + measure + ")" : aggregate + "(" + measure + ")";
        var items = new StringJoiner(", ");
        projected.forEach(items::add);
        items.add(expression + " AS measure");
        return "SELECT " + items + " FROM " + root + joins(access, root, tables)
                + (where.length() == 0 ? "" : " WHERE " + where)
                + (groups.isEmpty() ? "" : " GROUP BY " + String.join(", ", groups))
                + (having == null ? "" : " HAVING " + expression + " " + having.operator() + " :" + having.parameter());
    }

    private static String checkedTable(Access access, String field) {
        type(access, field);
        return table(field);
    }

    // Follow only child-to-parent edges from the measure so joins cannot multiply it.
    // Equal-length alternatives (including two foreign keys to one table) need clarification.
    private static String joins(Access access, String root, Set<String> targets) {
        if (targets.stream().allMatch(root::equals)) return "";
        var outgoing = new HashMap<String, List<SchemaLink>>();
        for (var link : access.joins()) outgoing.computeIfAbsent(link.source(), k -> new ArrayList<>()).add(link);
        var distance = new HashMap<String, Integer>();
        var previous = new HashMap<String, SchemaLink>();
        var ambiguous = new HashSet<String>();
        var queue = new ArrayDeque<String>();
        distance.put(root, 0);
        queue.add(root);
        while (!queue.isEmpty()) {
            String source = queue.removeFirst();
            int next = distance.get(source) + 1;
            for (var link : outgoing.getOrDefault(source, List.of())) {
                String target = link.target();
                if (!distance.containsKey(target)) {
                    distance.put(target, next);
                    previous.put(target, link);
                    queue.addLast(target);
                } else if (distance.get(target) == next && !previous.get(target).equals(link)) {
                    ambiguous.add(target);
                }
            }
        }
        var selected = new LinkedHashSet<SchemaLink>();
        for (String target : targets) {
            var path = new ArrayDeque<SchemaLink>();
            while (!target.equals(root)) {
                if (ambiguous.contains(target)) throw new ApiException(
                        422, "CLARIFICATION_REQUIRED", "AMBIGUOUS_RELATIONSHIP",
                        "Which relationship should connect the measure to the requested grouping or filter?");
                var link = previous.get(target);
                if (link == null) throw SqlCandidateException.link(JoinIssue.Kind.PLAN_PATH, 0, root + "->" + target);
                path.addFirst(link);
                target = link.source();
            }
            selected.addAll(path);
        }
        var sql = new StringBuilder();
        for (var link : selected) sql.append(" JOIN ").append(link.target()).append(" ON ").append(link.expression());
        return sql.toString();
    }
}
