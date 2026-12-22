package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;

import java.util.*;

/** Pairs each prompt format with the parser for its response contract. */
public interface SqlGenerationStrategy {
    /** A completion model may need a prefix. Parse the prefix and continuation together. */
    record Prompt(String instructions, String input, String prefix) {
        // Creates a prompt without a forced continuation prefix.
        public Prompt(String instructions, String input) {
            this(instructions, input, "");
        }

        // Combines the supplied prefix with the provider's continuation.
        public String complete(String continuation) {
            if (prefix.isEmpty() || continuation == null || continuation.isBlank()) return continuation;
            String output = continuation.strip();
            if (output.equals("CLARIFICATION_REQUIRED") || output.equals("REJECTED") || output.startsWith("REJECTED ")
                    || output.regionMatches(true, 0, prefix, 0, prefix.length())) return output;
            return prefix + " " + output;
        }
    }

    // Builds a prompt using the question, retrieval context, and retry feedback.
    default Prompt prompt(String question, Context context, SqlGenerator.Correction correction, Set<Reason> feedback) {
        return prompt(question, context, correction, feedback, null);
    }

    Prompt prompt(String question, Context context,
            SqlGenerator.Correction correction, Set<Reason> feedback, BindingIssue issue);

    // Parses the model response using the generation strategy's format.
    SqlGenerator.Candidate parse(String response, Context context);
}
