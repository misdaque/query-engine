package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;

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
        if (!feedback.isEmpty()) {
            var reasons = new StringJoiner("\n- ", "- ", "");
            feedback.forEach(reason -> reasons.add(reason.guidance));
            instructions += """

                    The previously generated SQL failed validation.
                    Reasons:
                    %s
                    Regenerate the query using named parameters and approved relationships.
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
        var candidate = StructuredResponseParser.parseCandidate(response);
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
