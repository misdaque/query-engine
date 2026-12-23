package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.execution.AnalyticalPlan;
import com.nl2query.query_engine.confidence.GenerationConfidence;
import com.nl2query.query_engine.execution.BusinessRationale;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.usage.TokenUsageRecorder;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;
import java.util.Set;

/**
 * Defines how the chat workflow turns a question, approved schema context, and optional
 * correction into a parameterized query for validation.
 */
public interface SqlGenerator {
    record Candidate(ParameterizedQuery query, BusinessRationale rationale, String generatedSql,
            AnalyticalPlan plan, GenerationConfidence confidence) {
        public Candidate(ParameterizedQuery query, BusinessRationale rationale, String generatedSql, AnalyticalPlan plan) {
            this(query, rationale, generatedSql, plan, null);
        }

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
    public record Correction(String originalQuestion, String previousSql, String correction,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> previousParameterTypes) {
        public Correction(String originalQuestion, String previousSql, String correction) {
            this(originalQuestion, previousSql, correction, Map.of());
        }

        Correction withoutTypes() {
            return new Correction(originalQuestion, previousSql, correction);
        }
    }

    // Generates a SQL candidate without recording token usage.
    default Candidate generate(String question, Context context, Correction correction, Set<Reason> feedback) {
        return generate(question, context, correction, feedback, TokenUsageRecorder.NONE);
    }

    Candidate generate(String question, Context context, Correction correction, Set<Reason> feedback,
            TokenUsageRecorder usage);

    default Candidate generate(String question, Context context, Correction correction, Set<Reason> feedback,
            TokenUsageRecorder usage, BindingIssue issue) {
        return generate(question, context, correction, feedback, usage);
    }
}
