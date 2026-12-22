package com.nl2query.query_engine.generation;

/** Shared by the structured and literal SQL profiles. */
final class AggregateGuidance {
    private AggregateGuidance() {}

    static final String RULES = """

            Additional supported aggregate expressions:
            Use COALESCE(aggregate, 0) with a literal zero for missing totals. Numeric + and - must include an aggregate.
            Use aggregate FILTER (WHERE condition) for conditional aggregates. Use only simple column comparisons, null tests, AND, OR and parentheses inside FILTER.
            For a base value plus all signed changes, add the base exactly once to COALESCE(SUM(signed_value), 0).
            Group by the base record key, displayed fields and base value. Never reverse signs or restrict the rows contributing to the sum.
            When two kinds of related records must both exist, test each kind separately in HAVING with COUNT(*) FILTER (WHERE kind = value) > zero AND COUNT(*) FILTER (WHERE kind = other_value) > zero.
            To include groups with zero qualifying activity, start with the grouping entity and LEFT JOIN the entire chain.
            Use COALESCE(SUM(stored_transaction_amount) FILTER (WHERE qualifying_condition), 0). Keep the qualifying condition inside FILTER, never in WHERE or ON.
            Use actual schema fields and follow the profile's binding rules. Do not use multiplication, division, casts or windows.
            """;
}
