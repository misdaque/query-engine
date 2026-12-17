package com.nl2query.query_engine.schema;

import java.util.Map;
import java.util.Set;

/** The existing demo calculation is available only when its inputs exist. */
public final class StudentPercentage {
    private StudentPercentage() {}

    public static final String TABLE = "academic.marks";
    public static final String EXPRESSION = "SUM(marks_obtained) * 100.0 / NULLIF(SUM(max_marks), 0)";

    public static boolean supported(Map<String, String> columns) {
        var numbers = Set.of("int2", "int4", "int8", "numeric");
        return numbers.contains(columns.getOrDefault("marks_obtained", ""))
                && numbers.contains(columns.getOrDefault("max_marks", ""));
    }
}
