package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.execution.SqlValidator.ValidatedQuery;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;

import java.time.*;
import java.time.format.TextStyle;
import java.util.*;
import java.util.regex.Pattern;

/** Only the inner SELECT comes from generation. All outer identifiers are local, positional and fixed. */
record StagedQuery(Operation operation, LocalDate earlier, LocalDate later) {
    enum Operation { MONTHLY_MAX, MONTHLY_MIN, GROUP_MAX, GROUP_MIN, DECREASE, INCREASE }

    private static final Pattern PERIODS = Pattern.compile(
            "(?i)\\bfrom ([a-z]+)(?: (\\d{4}))? to ([a-z]+) (\\d{4})\\b");
    private static final String FIRST = "stage_first", LAST = "stage_last";
    static final String PREFIX = "WITH stage_input(bucket, entity_key, entity_label, measure) AS (";
    private static final String NEXT = "), stage_totals AS (";
    private static final String MONTH = "CAST(DATE_TRUNC('month', bucket) AS date)";

    static StagedQuery requested(String question) {
        String q = question.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        boolean highest = q.matches(".*\\b(for each|per)\\b.*\\b(most|highest|largest|greatest)\\b.*");
        boolean lowest = q.matches(".*\\b(for each|per)\\b.*\\b(fewest|lowest|smallest)\\b.*");
        if (highest != lowest
                && q.matches(".*\\b(include|including|with) ties\\b.*")
                && !q.matches(".*\\b(not|exclude|(?:top|bottom) [0-9]+)\\b.*")) {
            boolean monthly = q.matches(".*\\b(each|per) (calendar )?month\\b.*");
            Operation rank = lowest ? Operation.GROUP_MIN : Operation.GROUP_MAX;
            if (monthly) rank = lowest ? Operation.MONTHLY_MIN : Operation.MONTHLY_MAX;
            return new StagedQuery(rank, null, null);
        }
        var m = PERIODS.matcher(q);
        if (!m.find() || !q.contains("both months")) return null;
        boolean down = q.matches(".*\\b(fell|dropped|decreased|declined)\\b.*");
        boolean up = q.matches(".*\\b(rose|grew|increased)\\b.*");
        if (down == up) return null;
        LocalDate first = month(m.group(1), m.group(2) == null ? m.group(4) : m.group(2));
        LocalDate last = month(m.group(3), m.group(4));
        if (first == null || last == null || !first.isBefore(last) || m.find()) return null;
        return new StagedQuery(down ? Operation.DECREASE : Operation.INCREASE, first, last);
    }

    private static LocalDate month(String name, String year) {
        for (Month month : Month.values())
            if (month.name().equalsIgnoreCase(name)
                    || month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH).equalsIgnoreCase(name))
                return LocalDate.of(Integer.parseInt(year), month, 1);
        return null;
    }

    boolean monthly() { return operation == Operation.MONTHLY_MAX || operation == Operation.MONTHLY_MIN; }
    boolean lowest() { return operation == Operation.GROUP_MIN || operation == Operation.MONTHLY_MIN; }
    boolean comparison() { return operation == Operation.DECREASE || operation == Operation.INCREASE; }

    // Keep the outer calculation out of the model's task. Retrieval and validation
    // still use the original request, including its period and direction.
    String inputQuestion(String question, Access access) {
        if (comparison()) {
            String context = PERIODS.matcher(question.replaceAll("\\s+", " ")).replaceFirst("")
                    .replaceAll("(?i)\\b(fell|dropped|decreased|declined|rose|grew|increased)\\b", "");
            return "Subject: " + context + "\nOnly return one row per base record for ALL dates. "
                    + "Show exactly the period date, entity ID, entity name and requested measure for that record. "
                    + "Group by record primary key, date, entity key and label. For net amounts also group by the base amount and include records without changes. No date filters, subqueries or comparisons.";
        }
        String context = question.replaceAll("(?i)\\b(include|including|with) ties\\b", "")
                .replaceAll("(?i)\\b(most|highest|largest|greatest|fewest|lowest|smallest)\\b", "");
        return "Subject: " + context + "\nOnly report every group before ranking. "
                + (monthly()
                    ? "Show the original date, entity ID, entity name and requested sum or count per date and entity. Preserve requested filters."
                    : partitionHint(question, access) + "Show partition field, entity ID, entity name and aggregate for each entity.")
                + " Exactly four outputs. No sorting or limit.";
    }

    // Ground the two grouping fields only when the requested dimension is
    // unambiguous in the retrieved scope. The hint grants no access.
    private static String partitionHint(String question, Access access) {
        String q = question.toLowerCase(Locale.ROOT);
        var candidates = new ArrayList<String>();
        access.columns().forEach((table, columns) -> access.primaryKey(table).ifPresent(key -> {
            for (String column : columns.keySet()) {
                String dimension = Pattern.quote(column.replace('_', ' '));
                if (!column.equals(key) && q.matches("(?s).*\\b(?:for each|per) " + dimension + "\\b.*"))
                    candidates.add(table + "." + column + ", " + table + "." + key);
            }
        }));
        return candidates.size() == 1 ? "Begin the SELECT and GROUP BY lists with " + candidates.getFirst()
                + ". Use no table aliases. " : "";
    }

    String instructions(String question) {
        String common = """

                For this request generate ONLY the intermediate grouped SELECT. The engine handles all ranking, ties, monthly rollup and comparisons afterwards.
                Exactly FOUR projections in this order. No WITH, window, ORDER BY, LIMIT, HAVING, date functions or additional outputs.
                """;
        if (comparison()) return common + """
                Select the original date column, entity primary key, entity display name, then the measure.
                For stored values use SUM(value) or COUNT(record key) from the measure table joined only to parents.
                Group by the first three columns and the measure record primary key. Preserve requested non-period filters.
                For net amounts use SELECT r.period_date, e.id, e.label, r.base_value + COALESCE(SUM(d.signed_amount), 0) AS net_value
                FROM records r JOIN owners e ON e.id = r.owner_id LEFT JOIN details d ON d.record_id = r.id
                GROUP BY r.period_date, e.id, e.label, r.id, r.base_value
                Use supplied schema-qualified tables. For net amounts include every record and all signed changes without WHERE. The engine selects both months.
                """;
        if (monthly()) return common + """
                Select the original date, ranked entity primary key, entity display name, then SUM(stored value) for totals or COUNT(record key) for counts.
                GROUP BY exactly the first three columns. Preserve requested row filters in WHERE. Use INNER JOINs.
                Never substitute a simple sum or count for an average or a distinct count. Reject unsupported measures.
                """;
        String guidance = common + """
                Select partition attribute, ranked entity primary key, entity display name, aggregate measure. GROUP BY exactly the first three columns.
                """;
        if (question.toLowerCase(Locale.ROOT).contains("end of")) guidance += """
                For a count still outstanding at day end use this pattern with actual identifiers and the profile's binding style:
                SELECT e.region, e.id, e.label, COUNT(d.id) FILTER (WHERE d.deadline < :cutoff AND (d.closed_date IS NULL OR d.closed_date > :cutoff)) AS total_count
                FROM entities e LEFT JOIN details d ON d.entity_id = e.id GROUP BY e.region, e.id, e.label
                Use fully qualified column names without table aliases.
                Use the same DATE cutoff for both strict comparisons. No separate WHERE. Use only the complete approved key in ON.
                """;
        return guidance;
    }

    private static void require(boolean valid) {
        if (!valid) throw new SqlCandidateException(Reason.GROUPING);
    }

    private static String table(String field) { return field.substring(0, field.lastIndexOf('.')); }

    private static String key(ValidatedQuery base, String table) {
        return table + "." + base.access.primaryKey(table).orElseThrow(() -> new SqlCandidateException(Reason.FIELD));
    }

    private static String type(ValidatedQuery base, String field) {
        return base.access.columns().get(table(field)).get(field.substring(field.lastIndexOf('.') + 1));
    }

    private static boolean numericSum(ValidatedQuery base, Expression e) {
        return e instanceof Function fn && fn.getName().equalsIgnoreCase("SUM")
                && fn.getParameters().get(0) instanceof Column column
                && Set.of("int2", "int4", "int8", "numeric").contains(type(base, base.resolved.get(column)));
    }

    // Only additive values can be summed across dates. A distinct key can repeat on another day.
    private static boolean additive(ValidatedQuery base, Expression measure) {
        return numericSum(base, measure) || (measure instanceof Function fn && !fn.isDistinct()
                && fn.getName().equalsIgnoreCase("COUNT") && fn.getParameters().get(0) instanceof Column);
    }

    // Walk the actual validated equalities. Each parent join preserves the record's grain.
    // Only the optional signed detail may introduce multiple rows for a record.
    private static void verifyRecordJoins(ValidatedQuery base, String record, String detail) {
        var select = base.select;
        if (select.getJoins() == null) {
            require(detail == null);
            return;
        }
        // Each validated join adds one new table. In this tree every parent must be
        // reached exactly once from the record, regardless of SQL join order.
        var reached = new HashSet<>(Set.of(record));
        boolean attached = false;
        for (var join : select.getJoins()) {
            String joined = ((Table) join.getFromItem()).getFullyQualifiedName();
            var matches = base.relationships.get(join);
            require(matches.size() == 1);
            var edge = matches.getFirst();
            if (joined.equals(detail)) {
                require(join.isLeft() && edge.source().equals(detail) && edge.target().equals(record));
                attached = true;
            } else {
                require(!edge.source().equals(detail) && !edge.target().equals(detail));
                require(reached.add(edge.target()));
            }
        }
        require(detail == null || attached);
    }

    private void verify(ValidatedQuery base) {
        var s = base.select;
        var items = s.getSelectItems();
        require(items.size() == 4 && s.getGroupBy() != null && s.getHaving() == null
                && s.getOrderByElements() == null && s.getLimit() == null && s.getDistinct() == null);
        var groups = new HashSet<String>();
        for (var e : s.getGroupBy().getGroupByExpressions()) groups.add(base.resolved.get(e));
        var fields = new ArrayList<String>();
        for (int i = 0; i < 3; i++) {
            require(items.get(i).getExpression() instanceof Column);
            String name = base.resolved.get(items.get(i).getExpression());
            require(groups.contains(name) && !fields.contains(name));
            fields.add(name);
        }
        require(fields.get(1).equals(key(base, table(fields.get(2)))));
        String source = table(fields.getFirst());
        if (comparison() || monthly())
            require("date".equals(type(base, fields.getFirst())));
        var measure = items.getLast().getExpression();
        if (comparison()) {
            var grain = new HashSet<>(fields);
            if (measure instanceof Addition add && add.getLeftExpression() instanceof Column col) {
                require(s.getWhere() == null && table(base.resolved.get(col)).equals(source));
                grain.add(key(base, source));
                grain.add(base.resolved.get(col));
                require(add.getRightExpression() instanceof Function fn && fn.getName().equalsIgnoreCase("COALESCE")
                        && numericSum(base, fn.getParameters().get(0)));
                var sum = (Function) ((Function) add.getRightExpression()).getParameters().get(0);
                String detail = table(base.resolved.get(sum.getParameters().get(0)));
                verifyRecordJoins(base, source, detail);
            } else {
                require(additive(base, measure));
                // The stage owns both periods. A second date range could truncate either total.
                require(!base.query().types().containsValue("DATE"));
                String record = table(base.resolved.get(((Function) measure).getParameters().get(0)));
                // Existing grouped sums may already be consolidated at the date owner's key.
                String owner = base.access.primaryKey(source).map(k -> source + "." + k).orElse(null);
                if (owner != null && groups.contains(owner) && numericSum(base, measure)
                        && s.getWhere() == null && !fields.contains(owner)) grain.add(owner);
                else grain.add(key(base, record));
                verifyRecordJoins(base, record, null);
            }
            require(grain.equals(groups));
        } else {
            require(groups.size() == 3);
            if (monthly()) require(additive(base, measure));
            else require(measure instanceof AnalyticExpression || measure instanceof Function);
        }
    }

    ParameterizedQuery compile(ValidatedQuery base) {
        verify(base);
        var input = base.query();
        var values = new HashMap<>(input.values());
        var types = new HashMap<>(input.types());
        if (comparison()) {
            require(!types.containsKey(FIRST) && !types.containsKey(LAST));
            types.put(FIRST, "DATE");
            types.put(LAST, "DATE");
            values.put(FIRST, earlier);
            values.put(LAST, later);
        }
        return new ParameterizedQuery(PREFIX + input.sql() + NEXT + suffix(), values, types);
    }

    private String suffix() {
        if (comparison()) {
            String delta = operation == Operation.DECREASE ? "earlier_total - later_total" : "later_total - earlier_total";
            return """
                    SELECT entity_key, entity_label,
                    SUM(measure) FILTER (WHERE %s = :stage_first) AS earlier_total,
                    SUM(measure) FILTER (WHERE %s = :stage_last) AS later_total
                    FROM stage_input GROUP BY entity_key, entity_label)
                    SELECT entity_label, earlier_total, later_total, %s AS %s, entity_key
                    FROM stage_totals WHERE %s > 0 ORDER BY entity_label, entity_key""".formatted(
                    MONTH, MONTH, delta, operation.name().toLowerCase(Locale.ROOT), delta);
        }
        String totals = monthly()
                ? "SELECT " + MONTH + " AS bucket, entity_key, entity_label, SUM(measure) AS measure "
                    + "FROM stage_input WHERE bucket IS NOT NULL GROUP BY " + MONTH + ", entity_key, entity_label"
                : "SELECT bucket, entity_key, entity_label, measure FROM stage_input";
        return totals + """
                ), stage_ranked AS (
                SELECT bucket, entity_key, entity_label, measure,
                DENSE_RANK() OVER (PARTITION BY bucket ORDER BY measure %s NULLS LAST) AS place
                FROM stage_totals)
                SELECT bucket, entity_label, measure, entity_key FROM stage_ranked
                WHERE place = 1 ORDER BY bucket, entity_label, entity_key""".formatted(lowest() ? "ASC" : "DESC");
    }

    record Stored(StagedQuery plan, ParameterizedQuery input) {}

    // Recognize the fixed envelope only. The validator checks the inner SELECT afresh,
    // then rebuilds and compares the entire statement before issuing an execution capability.
    static Stored unpack(ParameterizedQuery query) {
        int end = query.sql().indexOf(NEXT, PREFIX.length());
        require(end > PREFIX.length());
        var values = new HashMap<>(query.values());
        var types = new HashMap<>(query.types());
        for (var op : Operation.values()) {
            var plan = new StagedQuery(op, null, null);
            if (!query.sql().substring(end + NEXT.length()).equals(plan.suffix())) continue;
            if (plan.comparison()) {
                require("DATE".equals(types.remove(FIRST)) && "DATE".equals(types.remove(LAST)));
                var a = (LocalDate) values.remove(FIRST);
                var b = (LocalDate) values.remove(LAST);
                require(a.getDayOfMonth() == 1 && b.getDayOfMonth() == 1 && a.isBefore(b));
                plan = new StagedQuery(op, a, b);
            }
            return new Stored(plan, new ParameterizedQuery(query.sql().substring(PREFIX.length(), end), values, types));
        }
        throw new SqlCandidateException(Reason.GRAMMAR);
    }
}
