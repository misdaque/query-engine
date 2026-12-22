package com.nl2query.query_engine.common;

import java.util.Set;

/** Bounded diagnostic data. Neither SQL text nor parameter values belong here. */
public record BindingIssue(Kind issue, Clause clause, String parameter, String expression,
        String expectedType, String suppliedType) {
    public enum Clause { PARAMETERS, WHERE, HAVING, LIMIT, FILTER, COALESCE }
    public enum Kind {
        CONFLICTING_USES, MISSING_PARAMETER, UNUSED_PARAMETER, TYPE_MISMATCH, INVALID_VALUE, INVALID_NAME,
        MISSING_TYPE, MISSING_VALUE, DUPLICATE_PARAMETER, EXPECTED_VALUE, UNKNOWN_TYPE
    }

    private static final Set<String> TYPES = Set.of(
            "INTEGER", "BIGINT", "NUMERIC", "VARCHAR", "BOOLEAN", "DATE", "UUID");

    public BindingIssue {
        if (parameter != null && !parameter.matches("[a-z][a-z0-9_]{0,49}")) parameter = null;
        if (suppliedType != null && !TYPES.contains(suppliedType)) suppliedType = "UNKNOWN";
        if (expectedType != null && !TYPES.contains(expectedType)) expectedType = null;
        if (expression != null && !Set.of("COUNT", "SUM", "AVG", "MIN", "MAX", "COALESCE").contains(expression))
            expression = null;
    }

    public static BindingIssue declaration(Kind kind, String name, String type) {
        return new BindingIssue(kind, Clause.PARAMETERS, name, null, null, type);
    }
}
