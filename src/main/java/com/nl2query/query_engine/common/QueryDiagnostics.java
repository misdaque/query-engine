package com.nl2query.query_engine.common;

import java.util.List;

/** Ordered, bounded failure codes only. Raw candidates and provider responses stay out of the audit. */
public record QueryDiagnostics(int generationAttempts, List<String> validationFailures, String failureStage) {
    public QueryDiagnostics {
        validationFailures = List.copyOf(validationFailures);
    }
}
