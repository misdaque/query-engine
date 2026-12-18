package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;

import java.util.*;

/** Pairs each prompt format with the parser for its response contract. */
public interface SqlGenerationStrategy {
    /** A completion model may need a prefix. Parse the prefix and continuation together. */
    record Prompt(String instructions, String input, String prefix) {
        public Prompt(String instructions, String input) {
            this(instructions, input, "");
        }

        public String complete(String continuation) {
            if (prefix.isEmpty() || continuation == null || continuation.isBlank()) return continuation;
            String output = continuation.strip();
            if (output.equals("CLARIFICATION_REQUIRED") || output.equals("REJECTED")
                    || output.regionMatches(true, 0, prefix, 0, prefix.length())) return output;
            return prefix + " " + output;
        }
    }

    Prompt prompt(String question, Context context, ParameterizedQuery expected,
            SqlGenerator.Correction correction, Set<Reason> feedback);

    SqlGenerator.Candidate parse(String response, Context context);
}
