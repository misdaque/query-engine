package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;

import com.nl2query.query_engine.execution.AnalyticalPlan;
import com.nl2query.query_engine.execution.SqlCandidateException;
import com.nl2query.query_engine.execution.SqlValidator;

import java.util.*;

/** JSON chat contract with model-supplied typed parameters. */
public record StructuredSqlStrategy(SqlPromptBuilder prompts, SqlValidator validator) implements SqlGenerationStrategy {
    private static final java.util.regex.Pattern INLINE_FILTER = java.util.regex.Pattern.compile(
            "(?i)[=<>!]\\s*[+-]?(?:[0-9.]|true\\b|false\\b)");

    // Builds the structured generation prompt with any repair guidance.
    public Prompt prompt(String question, Context context,
            SqlGenerator.Correction correction, Set<Reason> feedback, BindingIssue issue) {
        var task = validator.generationQuestion(question, context.access());
        String input = issue == null ? prompts.input(task, context, correction)
                : prompts.input(task, context, correction, issue);
        String instructions = prompts.instructions();
        if (task.equals(question))
            instructions += AggregateGuidance.RULES + """
                    A calendar month is fully specified by month and year. Filter its date column with >= :start_date AND < :next_month using DATE parameters for the first day of each month, YYYY-MM-DD. No date functions or casts.
                    Use named parameters for filters and thresholds. For presence checks use > :zero where zero is BIGINT 0.
                    The literal 0 inside COALESCE is a structural default, not an input.
                    For a question asking for BOTH named kinds and ALL signed changes, follow this pattern using the supplied identifiers:
                    SELECT owner.label, r.base_value, r.base_value + COALESCE(SUM(d.signed_amount), 0) AS net_value
                    FROM records r JOIN owners owner ON owner.id = r.owner_id JOIN details d ON d.record_id = r.id
                    WHERE r.period >= :start_date AND r.period < :next_month
                    GROUP BY r.id, owner.label, r.base_value
                    HAVING COUNT(*) FILTER (WHERE d.kind = :first_kind) > :zero AND COUNT(*) FILTER (WHERE d.kind = :second_kind) > :zero
                    Match requested kinds by their category column, never infer kinds from the sign of an amount.
                    FILTER follows the closing parenthesis of the aggregate. Always group by the base record key even if omitted from SELECT.
                    Return just the requested display fields and measures.

                    """;
        if (task.equals(question) && correction == null && AnalyticalPlan.countOperator(question) != null)
            instructions += """
                    For ONE positive minimum count per entity prefer this alternative SUCCESS response. Use actual schema.table.column paths.
                    {"status":"SUCCESS","sql":null,"clarification":null,"rationale":null,
                     "parameters":[{"name":"minimum","type":"BIGINT","value":2}],
                     "plan":{"operation":"GROUP","entity":"schema.parent.label","dimensions":[],"aggregate":"COUNT",
                     "measure":"schema.child.id","filters":[{"field":"schema.child.attribute","operator":"IS_NULL"}],
                     "having":{"operator":">=","parameter":"minimum"}}}
                    Replace the example threshold, measure and filters with exactly what was asked. COUNT uses the counted record key.
                    COUNT_DISTINCT uses the requested distinct key. Put extra grouping fields in dimensions. Entity is the parent display field.
                    Use IS_NULL or IS_NOT_NULL only for a missing or present value. Omit parameter on these filters.
                    For stored values use a comparison such as {"field":"schema.child.attribute","operator":"=","parameter":"kind"}
                    with a typed parameter. Use filters [] when unfiltered. Follow supplied business definitions. Clarify ambiguous meanings.
                    The engine derives parent joins. Use only > or >= with a BIGINT threshold that excludes zero counts.
                    Use ordinary SQL for multiple thresholds, multiple measures, optional groups, ordering or other unsupported requirements.
                    Never drop a condition. For a positive child count use INNER JOIN with key equalities only, row filters in WHERE and COUNT in HAVING.
                    """;
        if (task.equals(question) && correction == null && !AnalyticalPlan.requiresCutoff(question))
            instructions += """
                    For simple analytical requests prefer the following alternative SUCCESS form. Supply sql null and one plan.
                    {"status":"SUCCESS","sql":null,"parameters":[],"clarification":null,"rationale":null,
                     "plan":{"operation":"GROUP","dimensions":[],"entity":null,"aggregate":"COUNT","measure":"schema.table.column","filters":[]}}
                    Use actual schema.table.column paths only. Never put SQL or aliases inside plan. The engine derives keys and joins.
                    GROUP computes one aggregate per combination of dimensions. For results by individual entity, put its display field in entity, not dimensions.
                    "By <entity>" means one result per primary key even if names repeat. Never place an entity name alone in dimensions.
                    Example for totals by related entity:
                    {"operation":"GROUP","dimensions":[],"entity":"schema.owners.label","aggregate":"SUM","measure":"schema.records.amount","filters":[]}
                    Use entity null for grouping by shared attributes alone, such as a date or a status.
                    RANK keeps all entities tied for the highest measure within one dimension. RANK_LOWEST keeps the lowest.
                    MONTHLY_RANK and MONTHLY_RANK_LOWEST rank monthly sums or counts using one original date field.
                    Monthly rankings and comparisons support SUM or COUNT only. Never approximate distinct counts or averages.
                    For a comparison requiring both months, use DECREASE when the later total is lower, INCREASE when it is higher.
                    Example plan for a decrease (use the supplied schema and requested months):
                    {"operation":"DECREASE","dimensions":["schema.records.period_date"],"entity":"schema.owners.label","aggregate":"SUM","measure":"schema.records.amount","filters":[],"earlier":"2024-12","later":"2025-03"}
                    Require both months explicitly identified. Use chronological YYYY-MM without a day. The only dimension is a date on the measure table or a related parent.
                    Keep requested row filters. The engine applies the two comparison periods. All non-GROUP operations require entity.
                    Aggregate is COUNT, COUNT_DISTINCT, SUM, AVG, MIN or MAX on one stored field. Filters are ANDed objects
                    {"field":"schema.table.column","operator":"=","parameter":"name"} referring to the typed parameters without a colon. For IS_NULL and IS_NOT_NULL omit parameter.
                    Use only for inner joins from measure to parents. Use ordinary SQL without plan for calculations, HAVING, ordering, limits, optional matches,
                    multiple measures or other requirements that a plan cannot represent. Never discard conditions to fit a plan.
                    """;
        if (!feedback.isEmpty()) {
            var reasons = new StringJoiner("\n- ", "- ", "");
            feedback.forEach(reason -> reasons.add(reason.guidance));
            instructions += """

                    The previously generated SQL failed validation.
                    Reasons:
                    %s
                    Regenerate the response using approved relationships and named parameters for filters.
                    Preserve the original user intent and any requested refinement.
                    Return only the required JSON object.
                    """.formatted(reasons);
        }
        if (issue != null)
            instructions += """

                    Use bindingIssue as diagnostic data for the last attempt. Match the expected type and
                    JSON value format. Supply each referenced parameter exactly once and remove unused ones.
                    For CONFLICTING_USES use separate parameters for different fields.
                    For an expected value, use a typed parameter on the right of the comparison.
                    """;
        return new Prompt(instructions + validator.stageInstructions(question), input);
    }

    // Parses the model response using the structured output contract.
    public SqlGenerator.Candidate parse(String response, Context context) {
        var candidate = StructuredResponseParser.parseCandidate(response, context.access());
        if (candidate.plan() != null) return candidate;
        var query = candidate.query();
        if (!query.sql().contains("'") && !INLINE_FILTER.matcher(query.sql()).find()) return candidate;
        try {
            var normalized = validator.parameterize(query, context.access());
            return new SqlGenerator.Candidate(normalized, candidate.rationale(), candidate.generatedSql());
        } catch (SqlCandidateException failure) {
            throw failure.withGeneratedSql(candidate.generatedSql());
        }
    }
}
