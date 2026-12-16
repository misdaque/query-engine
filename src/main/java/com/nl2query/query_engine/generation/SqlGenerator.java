package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.execution.Query;
import com.nl2query.query_engine.retrieval.SchemaRetriever.Context;

/**
 * Defines how the chat workflow turns a question, approved schema context, and optional
 * correction into a parameterized query for validation.
 */
public interface SqlGenerator {
    Query generate(
            String question, Context context, Query expected, PromptBuilder.Correction correction);
}
