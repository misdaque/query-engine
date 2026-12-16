package com.nl2query.query_engine.cache;

import static com.nl2query.query_engine.schema.SchemaAllowlist.EMPLOYEE;

import com.nl2query.query_engine.execution.ParameterizedQuery;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Recognizes a limited set of complete employee questions and derives their operation, filters,
 * and comparison operator. It builds canonical SQL and fresh typed parameters so the cache can
 * distinguish a change in salary from a change in meaning.
 */
public final class EmployeeQueryParser {
    private EmployeeQueryParser() {}

    private static final Pattern SENTENCE =
            Pattern.compile(
                    "(show|list|find|count|calculate average salary of|calculate total salary of) (?:all"
                        + " )?(?:employees?|employee123|emp|empl|staff(?: members)?)(?:"
                        + " (?:(?:working|located) )?in"
                        + " (bangalore|bengaluru|mumbai|delhi|hyderabad))?(?: (?:and"
                        + " )?(?:earning|with salary) (greater than or equal to|less than or equal"
                        + " to|at least|at most|more than|greater than|above|over|less"
                        + " than|below|under|exactly|equal to|>=|<=|>|<|=)"
                        + " ?([0-9]{1,10}(?:\\.[0-9]{1,2})?)(?: (lakhs?))?)?[?.]?");

    /**
     * Pairs the structural signature used for comparison with a canonical query containing the
     * incoming values.
     */
    public record Match(Map<String, Object> signature, ParameterizedQuery query) {}

    public static Optional<Match> extract(String question) {
        var m = SENTENCE.matcher(question.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " "));
        if (!m.matches()) return Optional.empty();
        String operation =
                switch (m.group(1)) {
                    case "count" -> "COUNT";
                    case "calculate average salary of" -> "AVG";
                    case "calculate total salary of" -> "SUM";
                    default -> "LIST";
                };
        String projection =
                switch (operation) {
                    case "LIST" -> "employee_id, employee_name";
                    case "COUNT" -> "COUNT(*)";
                    default -> operation + "(salary)";
                };
        var filters = new ArrayList<String>();
        var values = new HashMap<String, Object>();
        var types = new HashMap<String, String>();
        String city = m.group(2);
        if (city != null) {
            filters.add("location = :location");
            values.put(
                    "location",
                    city.equals("bengaluru")
                            ? "Bangalore"
                            : Character.toUpperCase(city.charAt(0)) + city.substring(1));
            types.put("location", "VARCHAR");
        }
        String op = "NONE";
        if (m.group(3) != null) {
            op =
                    switch (m.group(3)) {
                        case "greater than or equal to", "at least", ">=" -> "GTE";
                        case "less than or equal to", "at most", "<=" -> "LTE";
                        case "more than", "greater than", "above", "over", ">" -> "GT";
                        case "less than", "below", "under", "<" -> "LT";
                        default -> "EQ";
                    };
            var amount = new BigDecimal(m.group(4));
            if (m.group(5) != null) amount = amount.movePointRight(5);
            if (amount.compareTo(BigDecimal.TEN.pow(10)) >= 0) return Optional.empty();
            filters.add(
                    "salary "
                            + Map.of("GT", ">", "LT", "<", "GTE", ">=", "LTE", "<=", "EQ", "=")
                                    .get(op)
                            + " :salary");
            values.put("salary", amount);
            types.put("salary", "NUMERIC");
        }
        String sql =
                "SELECT "
                        + projection
                        + " FROM "
                        + EMPLOYEE
                        + (filters.isEmpty() ? "" : " WHERE " + String.join(" AND ", filters));
        return Optional.of(
                new Match(
                        Map.of(
                                "table",
                                EMPLOYEE,
                                "operation",
                                operation,
                                "locationFilter",
                                city != null,
                                "salaryOperator",
                                op),
                        new ParameterizedQuery(sql, values, types)));
    }
}
