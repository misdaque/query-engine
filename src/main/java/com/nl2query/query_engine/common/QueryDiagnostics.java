package com.nl2query.query_engine.common;

import com.nl2query.query_engine.usage.TokenUsageSummary;

import java.util.List;

/** Older history entries have no token usage. Raw candidates and model responses stay out of the audit. */
public record QueryDiagnostics(int generationAttempts, List<String> validationFailures, String failureStage,
        TokenUsageSummary tokenUsage) {
    public QueryDiagnostics {
        validationFailures = List.copyOf(validationFailures);
    }
}
