package com.nl2query.query_engine.generation;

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
            SqlGenerator.Correction correction, Set<Reason> feedback) {
        String input = prompts.input(question, context, correction);
        String instructions = prompts.instructions();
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
        return new Prompt(instructions, input);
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
