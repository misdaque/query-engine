package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.confidence.GenerationConfidence;
import com.nl2query.query_engine.execution.BusinessRationale;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.usage.TokenUsageRecorder;

import java.util.Set;

/**
 * Defines how the chat workflow turns a question, approved schema context, and optional
 * correction into a parameterized query for validation.
 */
public interface SqlGenerator {
    record Candidate(ParameterizedQuery query, BusinessRationale rationale, String generatedSql,
            GenerationConfidence confidence) {
        public Candidate(ParameterizedQuery query, BusinessRationale rationale) {
            this(query, rationale, query.sql(), null);
        }

        public Candidate(ParameterizedQuery query, BusinessRationale rationale, String generatedSql) {
            this(query, rationale, generatedSql, null);
        }
    }

    /**
     * Supplies the original question, previously executed SQL, and requested change for a
     * refinement prompt.
     */
    public record Correction(String originalQuestion, String previousSql, String correction) {}

    // Generates a SQL candidate without recording token usage.
    default Candidate generate(String question, Context context, Correction correction, Set<Reason> feedback) {
        return generate(question, context, correction, feedback, TokenUsageRecorder.NONE);
    }

    // Generates a SQL candidate from the question, context, and retry feedback.
    Candidate generate(
            String question,
            Context context,
            Correction correction,
            Set<Reason> feedback, TokenUsageRecorder usage);
}
