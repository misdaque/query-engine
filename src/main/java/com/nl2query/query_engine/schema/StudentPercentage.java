package com.nl2query.query_engine.schema;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The existing demo calculation is available only when its inputs exist. */
public final class StudentPercentage {
    private StudentPercentage() {}

    public static final String TABLE = "academic.marks";
    public static final String EXPRESSION = "SUM(marks_obtained) * 100.0 / NULLIF(SUM(max_marks), 0)";

    private static final Pattern PERCENT = Pattern.compile("(?i)%|\\bpercent(?:age)?s?\\b");
    private static final Pattern DEPARTMENT = Pattern.compile("(?i)\\b(departments?|dept|cs|computer science)\\b");
    private static final Pattern COURSE_SCOPE = Pattern.compile(
            "(?i)\\b(enrol\\w*|courses?|classes|class|offerings?|subjects?|teachers?|instructors?|professors?|"
                    + "taught|teaching|semesters?|years?|[12][0-9]{3}|registrations?|credits?|rooms?)\\b");

    public static boolean requested(String question) {
        return PERCENT.matcher(question).find();
    }

    // Enrollment covers only course-linked marks. An overall department percentage must
    // include historical marks as well. Keep the full graph for course-specific questions.
    public static boolean departmentSummary(String question) {
        return requested(question) && DEPARTMENT.matcher(question).find()
                && !COURSE_SCOPE.matcher(question).find();
    }

    public static boolean supported(Map<String, String> columns) {
        var numbers = Set.of("int2", "int4", "int8", "numeric");
        return numbers.contains(columns.getOrDefault("marks_obtained", ""))
                && numbers.contains(columns.getOrDefault("max_marks", ""));
    }
}
