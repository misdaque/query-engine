package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.common.JoinIssue;

/**
 * Marks a correctable model output. Only fixed guidance can reach the system prompt.
 * Public messages describe the problem without exposing rejected SQL or database messages.
 */
public final class SqlCandidateException extends ApiException {
    public enum Reason {
        FORMAT("Return exactly status, sql, parameters (an array), clarification and rationale with the required JSON types."),
        PLAN("For an analytical plan use sql null and only supported fields. Supply exactly one dimension for ranking or comparison. For comparisons use a date on the measure table or its parent, chronological YYYY-MM periods, and the requested direction."),
        LITERAL("Hardcoded string literals are prohibited. Replace each with a :named parameter and supply its typed value."),
        BINDING("Use :named parameters for values. Supply exactly the referenced names with matching column types and JSON values."),
        FIELD("Select explicit approved columns. Qualify ambiguous columns with their local table alias."),
        TABLE("Use only schema-qualified tables from the supplied schema."),
        LINK("Use every equality of one supplied relationship in ON, joined by AND. Do not add filters in ON."),
        LOOKUP("Use an approved INNER JOIN or a one-level IN lookup selecting one related key with a parameterized WHERE filter."),
        HAVING("Use GROUP BY and HAVING with a supported aggregate compared to a typed named parameter or another compatible aggregate. Never put an aggregate in WHERE or use its alias in HAVING."),
        COVERAGE("The compared DISTINCT keys are equal on every INNER JOIN row. To test coverage, keep all required records and LEFT JOIN the matching child table. Compare COUNT(DISTINCT child foreign key) to COUNT(DISTINCT parent key). Do not count child event IDs or filter out unmatched rows."),
        EXPRESSION("Use SUM(column) FILTER (WHERE column = :value) for conditional totals, COUNT(*) FILTER (WHERE column = :value) for group eligibility and COALESCE(aggregate, 0) for missing totals. Use only numeric addition or subtraction with aggregates."),
        GROUPING("Include all non-aggregated fields in GROUP BY, including fields used in arithmetic."),
        CALCULATION("Use stored fields or simple aggregates. Custom calculations are unsupported."),
        GRAMMAR("Use a single supported read-only SELECT with explicit columns, approved joins and named parameters."),
        DISTINCT("Use COUNT(DISTINCT key) only for a primary key or approved foreign key. Use IN for membership filters."),
        DATABASE("PostgreSQL rejected the expression. Check types, aliases and grouping of non-aggregate columns."),
        MULTIPLE_ROWS("A scalar subquery returned multiple rows. Use IN instead of = for this lookup.");

        public final String guidance;

        // Stores the guidance for repairing a candidate rejection.
        Reason(String guidance) {
            this.guidance = guidance;
        }

        // Returns the public message for this candidate failure reason.
        String userMessage() {
            return switch (this) {
                case EXPRESSION, GROUPING, HAVING -> "I couldn't apply the cutoff to the calculated result. Specify what to calculate, who to calculate it for, and the cutoff.";
                case COVERAGE -> "I couldn't verify that every required record had a match. Specify which records must be covered.";
                case CALCULATION -> "Custom calculations are unavailable. Ask for the underlying fields or a stored result.";
                case BINDING, LITERAL -> "I couldn't verify a filter value. Try specifying the field, comparison and value together.";
                case TABLE, FIELD -> "I couldn't match a requested detail to the available data. Try naming the records and fields you need.";
                case LINK, LOOKUP -> "I couldn't connect the requested records. Try describing how they are related.";
                case DISTINCT -> "I couldn't tell which records to count once. Specify what should be counted, such as people or transactions.";
                case MULTIPLE_ROWS -> "Several records matched a lookup that needed one. Narrow the match or ask for all matches.";
                case PLAN -> "I couldn't verify the analytical plan. Specify the measure, grouping and any periods to compare.";
                case FORMAT -> "The model returned an answer I couldn't read. Try asking one question at a time.";
                case GRAMMAR -> "The model produced a query that failed the read-only query checks. Try asking for one measure and its filters.";
                case DATABASE -> "The database couldn't run the generated query. Try simplifying the fields or grouping you requested.";
            };
        }
    }

    public final Reason reason;
    private BindingIssue bindingIssue;

    public SqlCandidateException withBindingIssue(BindingIssue issue) {
        bindingIssue = issue;
        return this;
    }

    public BindingIssue bindingIssue() {
        return bindingIssue;
    }

    private JoinIssue joinIssue;
    private String joinShape;

    static SqlCandidateException link(JoinIssue.Kind kind, int position, String shape) {
        var failure = new SqlCandidateException(Reason.LINK);
        failure.joinIssue = new JoinIssue(kind, position);
        failure.joinShape = shape;
        return failure;
    }

    public JoinIssue joinIssue() { return joinIssue; }

    // Request-local comparison only. Never send a rejected expression to a model or audit record.
    public boolean repeatsJoin(SqlCandidateException other) {
        return other != null && joinIssue != null && joinIssue.equals(other.joinIssue)
                && joinShape != null && joinShape.equals(other.joinShape);
    }

    private String generatedSql;

    public SqlCandidateException withGeneratedSql(String sql) {
        generatedSql = sql;
        return this;
    }

    public String generatedSql() {
        return generatedSql;
    }

    // Preserve FORMAT retry handling, including the SQLCoder completion prefix.
    public static SqlCandidateException emptyResponse() {
        return new SqlCandidateException(Reason.FORMAT, 503, "INVALID_MODEL_OUTPUT", "EMPTY_RESPONSE",
                "The model returned an empty answer. Try again or ask for one result at a time.");
    }

    // Creates a candidate failure with the default public error.
    public SqlCandidateException(Reason reason) {
        this(reason, ApiException.rejected());
    }

    // Preserves the API details of a candidate failure while assigning a retry reason.
    public SqlCandidateException(Reason reason, ApiException problem) {
        this(reason, problem.status, problem.code, reason.name(), reason.userMessage());
    }

    // Stores the retry reason and the API error details.
    private SqlCandidateException(Reason reason, int status, String code, String reasonCode, String message) {
        super(status, code, reasonCode, message);
        this.reason = reason;
    }
}
