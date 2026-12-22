package com.nl2query.query_engine.common;

import com.nl2query.query_engine.usage.TokenUsageSummary;

import java.util.List;

/** Older history entries have no token usage. Raw candidates and model responses stay out of the audit. */
public record QueryDiagnostics(int generationAttempts, List<String> validationFailures, String failureStage,
        TokenUsageSummary tokenUsage, List<AttemptIssue> bindingIssues, List<AttemptJoin> joinIssues) {
    public record AttemptJoin(int attempt, JoinIssue detail) {}

    public QueryDiagnostics(int generationAttempts, List<String> validationFailures, String failureStage,
            TokenUsageSummary tokenUsage, List<AttemptIssue> bindingIssues) {
        this(generationAttempts, validationFailures, failureStage, tokenUsage, bindingIssues, List.of());
    }

    public record AttemptIssue(int attempt, BindingIssue detail) {}

    public QueryDiagnostics(int generationAttempts, List<String> validationFailures, String failureStage,
            TokenUsageSummary tokenUsage) {
        this(generationAttempts, validationFailures, failureStage, tokenUsage, List.of());
    }

    // Copies the validation failure list for a stable diagnostics snapshot.
    public QueryDiagnostics {
        validationFailures = List.copyOf(validationFailures);
        joinIssues = joinIssues == null ? List.of() : List.copyOf(joinIssues);
        bindingIssues = bindingIssues == null ? List.of() : List.copyOf(bindingIssues);
    }
}
