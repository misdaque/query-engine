package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.ApiException;

/**
 * Marks a correctable model output. Only fixed guidance can reach the system prompt.
 * The public error stays generic and never includes rejected SQL or database messages.
 */
public final class SqlCandidateException extends ApiException {
    public enum Reason {
        FORMAT("Return exactly status, sql, parameters (an array) and clarification with the required JSON types."),
        CANONICAL("Copy canonicalEmployeeQuery exactly, including its parameter names, values and types."),
        LITERAL("Hardcoded string literals are prohibited. Replace each with a :named parameter and supply its typed value."),
        BINDING("Use :named parameters for values. Supply exactly the referenced names with matching column types and JSON values."),
        FIELD("Select explicit approved columns. Qualify ambiguous columns with their local table alias."),
        TABLE("Use only schema-qualified tables from the supplied schema."),
        LINK("Match only the two key columns of a supplied join relationship."),
        LOOKUP("Use an approved INNER JOIN or a one-level IN lookup selecting one related key with a parameterized WHERE filter."),
        GRAMMAR("Use a single supported read-only SELECT with explicit columns, approved joins and named parameters."),
        DISTINCT("Use COUNT(DISTINCT key) only for a primary key or approved foreign key. Use IN for membership filters."),
        DATABASE("PostgreSQL rejected the expression. Check types, aliases and grouping of non-aggregate columns."),
        MULTIPLE_ROWS("A scalar subquery returned multiple rows. Use IN instead of = for this lookup.");

        public final String guidance;

        Reason(String guidance) {
            this.guidance = guidance;
        }
    }

    public final Reason reason;

    public SqlCandidateException(Reason reason) {
        this(reason, ApiException.rejected());
    }

    public SqlCandidateException(Reason reason, ApiException problem) {
        super(problem.status, problem.code, problem.getMessage());
        this.reason = reason;
    }
}
