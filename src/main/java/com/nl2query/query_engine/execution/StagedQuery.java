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
    enum Operation { MONTHLY_MAX, GROUP_MAX, DECREASE, INCREASE }

    private static final Pattern PERIODS = Pattern.compile(
            "(?i)\\bfrom ([a-z]+)(?: (\\d{4}))? to ([a-z]+) (\\d{4})\\b");
    private static final String FIRST = "stage_first", LAST = "stage_last";
    static final String PREFIX = "WITH stage_input(bucket, entity_key, entity_label, measure) AS (";
    private static final String NEXT = "), stage_totals AS (";
    private static final String MONTH = "CAST(DATE_TRUNC('month', bucket) AS date)";

    static StagedQuery requested(String question) {
        String q = question.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (q.matches(".*\\b(for each|per)\\b.*\\b(most|highest|largest|greatest)\\b.*")
                && q.matches(".*\\b(include|including|with) ties\\b.*")
                && !q.matches(".*\\b(not|exclude|top [0-9]+)\\b.*")) {
            boolean monthly = q.matches(".*\\b(each|per) (calendar )?month\\b.*");
            return new StagedQuery(monthly ? Operation.MONTHLY_MAX : Operation.GROUP_MAX, null, null);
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

    boolean comparison() { return operation == Operation.DECREASE || operation == Operation.INCREASE; }

    // Keep the outer calculation out of the model's task. Retrieval and validation
    // still use the original request, including its period and direction.
    String inputQuestion(String question, Access access) {
        if (comparison()) {
            String context = PERIODS.matcher(question.replaceAll("\\s+", " ")).replaceFirst("")
                    .replaceAll("(?i)\\b(fell|dropped|decreased|declined|rose|grew|increased)\\b", "");
            return "Subject: " + context + "\nOnly return one row per base record for ALL dates. "
                    + "Show exactly the period date, owner ID, owner name and net amount for that record. "
                    + "Include records without changes. Group by the record primary key as well as the date, owner key, name and base amount. No filters, subqueries or comparisons. Empty parameters.";
        }
        String context = question.replaceAll("(?i)\\b(include|including|with) ties\\b", "")
                .replaceAll("(?i)\\b(most|highest|largest|greatest)\\b", "");
        return "Subject: " + context + "\nOnly report every group before ranking. "
                + (operation == Operation.MONTHLY_MAX
                    ? "Use ALL available dates. Show transaction date, entity ID, entity name and total amount per date and entity."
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
                Select the record's month date column, owner primary key, owner display name, then the numeric total per record.
                For net amounts use SELECT r.period_date, e.id, e.label, r.base_value + COALESCE(SUM(d.signed_amount), 0) AS net_value
                FROM records r JOIN owners e ON e.id = r.owner_id LEFT JOIN details d ON d.record_id = r.id
                GROUP BY r.period_date, e.id, e.label, r.id, r.base_value
                Use supplied schema-qualified tables. Include every record and all signed changes. No WHERE or date parameters, the engine selects both months.
                """;
        if (operation == Operation.MONTHLY_MAX) return common + """
                Select the original transaction date, ranked entity primary key, entity display name, SUM(stored line amount) AS total_value.
                GROUP BY exactly the first three columns. Filter the requested transaction status in WHERE. Use INNER JOINs.
                """;
        String guidance = common + """
                Select partition attribute, ranked entity primary key, entity display name, aggregate measure. GROUP BY exactly the first three columns.
                """;
        if (question.toLowerCase(Locale.ROOT).contains("end of")) guidance += """
                For a count still outstanding at day end use this pattern with actual identifiers and the profile's binding style:
                SELECT e.region, e.id, e.label, COUNT(d.id) FILTER (WHERE d.deadline < :cutoff AND (d.closed_date IS NULL OR d.closed_date > :cutoff)) AS total_count
                FROM entities e LEFT JOIN details d ON d.entity_id = e.id GROUP BY e.region, e.id, e.label
                Use fully qualified column names without table aliases.
                Use the same DATE cutoff for both strict comparisons. No separate WHERE. Use only the key equality in ON.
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
        if (operation != Operation.GROUP_MAX)
            require("date".equals(type(base, fields.getFirst())));
        var measure = items.getLast().getExpression();
        if (comparison()) {
            String recordKey = key(base, source);
            require(groups.contains(recordKey) && s.getWhere() == null);
            var grain = new HashSet<>(fields);
            grain.add(recordKey);
            if (measure instanceof Addition add && add.getLeftExpression() instanceof Column col) {
                require(table(base.resolved.get(col)).equals(source) && s.getJoins() != null
                        && s.getJoins().getLast().isLeft());
                grain.add(base.resolved.get(col));
                require(add.getRightExpression() instanceof Function fn && fn.getName().equalsIgnoreCase("COALESCE")
                        && numericSum(base, fn.getParameters().get(0)));
                var sum = (Function) ((Function) add.getRightExpression()).getParameters().get(0);
                String detail = table(base.resolved.get(sum.getParameters().get(0)));
                require(detail.equals(((Table) s.getJoins().getLast().getFromItem()).getFullyQualifiedName())
                        && base.tables().size() == 3
                        && base.access.joins().stream().anyMatch(link -> link.source().equals(detail)
                            && link.target().equals(source)));
            } else require(numericSum(base, measure));
            require(grain.containsAll(groups));
        } else {
            require(groups.size() == 3);
            if (operation == Operation.MONTHLY_MAX) require(numericSum(base, measure));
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
        String totals = operation == Operation.MONTHLY_MAX
                ? "SELECT " + MONTH + " AS bucket, entity_key, entity_label, SUM(measure) AS measure "
                    + "FROM stage_input WHERE bucket IS NOT NULL GROUP BY " + MONTH + ", entity_key, entity_label"
                : "SELECT bucket, entity_key, entity_label, measure FROM stage_input";
        return totals + """
                ), stage_ranked AS (
                SELECT bucket, entity_key, entity_label, measure,
                DENSE_RANK() OVER (PARTITION BY bucket ORDER BY measure DESC NULLS LAST) AS place
                FROM stage_totals)
                SELECT bucket, entity_label, measure, entity_key FROM stage_ranked
                WHERE place = 1 ORDER BY bucket, entity_label, entity_key""";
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
