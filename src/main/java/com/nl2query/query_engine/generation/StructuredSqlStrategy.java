package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;

import java.util.*;

/** JSON chat contract with model-supplied typed parameters. */
public record StructuredSqlStrategy(SqlPromptBuilder prompts) implements SqlGenerationStrategy {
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
        return StructuredResponseParser.parseCandidate(response);
    }
}
