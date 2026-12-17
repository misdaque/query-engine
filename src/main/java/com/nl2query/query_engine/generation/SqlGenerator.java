package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;

import java.util.Set;

/**
 * Defines how the chat workflow turns a question, approved schema context, and optional
 * correction into a parameterized query for validation.
 */
public interface SqlGenerator {
    ParameterizedQuery generate(
            String question,
            Context context,
            ParameterizedQuery expected,
            SqlPromptBuilder.Correction correction,
            Set<Reason> feedback);
}
