package com.nl2query.query_engine.security;

import com.nl2query.query_engine.usage.TokenUsageRecorder;

/** Return only when the question may proceed to retrieval and independent SQL validation. */
public interface IntentGuard {
    /** Checks the prepared question before retrieval and records any model usage, including on rejection. */
    void check(String input, TokenUsageRecorder usage);

    /** Runs the same checks for callers that do not collect per-request usage. */
    default void check(String input) {
        check(input, TokenUsageRecorder.NONE);
    }
}
