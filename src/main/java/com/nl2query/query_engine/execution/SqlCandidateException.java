package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.ApiException;

/**
 * Marks a correctable model output. Only fixed guidance can reach the system prompt.
 * Public messages describe the problem without exposing rejected SQL or database messages.
 */
public final class SqlCandidateException extends ApiException {
    public enum Reason {
        FORMAT("Return exactly status, sql, parameters (an array), clarification and rationale with the required JSON types."),
        CANONICAL("Copy canonicalEmployeeQuery exactly, including its parameter names, values and types."),
        LITERAL("Hardcoded string literals are prohibited. Replace each with a :named parameter and supply its typed value."),
        BINDING("Use :named parameters for values. Supply exactly the referenced names with matching column types and JSON values."),
        FIELD("Select explicit approved columns. Qualify ambiguous columns with their local table alias."),
        TABLE("Use only schema-qualified tables from the supplied schema."),
        LINK("Match only the two key columns of a supplied join relationship."),
        LOOKUP("Use an approved INNER JOIN or a one-level IN lookup selecting one related key with a parameterized WHERE filter."),
        HAVING("Use GROUP BY and HAVING with a full approved aggregate or percentage expression compared to a typed named parameter. Never put an aggregate in WHERE or use its alias in HAVING."),
        METRIC("Use the supplied studentPercentage formula exactly, including 100.0 and NULLIF. Use a NUMERIC percentage threshold in HAVING."),
        GRAMMAR("Use a single supported read-only SELECT with explicit columns, approved joins and named parameters."),
        DISTINCT("Use COUNT(DISTINCT key) only for a primary key or approved foreign key. Use IN for membership filters."),
        DATABASE("PostgreSQL rejected the expression. Check types, aliases and grouping of non-aggregate columns."),
        MULTIPLE_ROWS("A scalar subquery returned multiple rows. Use IN instead of = for this lookup.");

        public final String guidance;

        Reason(String guidance) {
            this.guidance = guidance;
        }

        String userMessage() {
            return switch (this) {
                case HAVING -> "I couldn't apply the cutoff to the calculated result. Specify what to calculate, who to calculate it for, and the cutoff.";
                case METRIC -> "I couldn't verify the calculation. For a student percentage, specify whether to combine all marks or use a particular subject.";
                case BINDING, LITERAL -> "I couldn't verify a filter value. Try specifying the field, comparison and value together.";
                case TABLE, FIELD -> "I couldn't match a requested detail to the available data. Try naming the records and fields you need.";
                case LINK, LOOKUP -> "I couldn't connect the requested records. Try describing how they are related.";
                case DISTINCT -> "I couldn't tell which records to count once. Specify what should be counted, such as students or exams.";
                case MULTIPLE_ROWS -> "Several records matched a lookup that needed one. Narrow the match or ask for all matches.";
                case CANONICAL -> "I couldn't confirm that the employee filters matched your request. Try stating each condition separately.";
                case FORMAT -> "I couldn't interpret the generated answer. Please try again.";
                case GRAMMAR, DATABASE -> "I couldn't build a supported calculation for this request. Try asking for one measure and its filters at a time.";
            };
        }
    }

    public final Reason reason;

    public SqlCandidateException(Reason reason) {
        this(reason, ApiException.rejected());
    }

    public SqlCandidateException(Reason reason, ApiException problem) {
        super(problem.status, problem.code, reason.userMessage());
        this.reason = reason;
    }
}
