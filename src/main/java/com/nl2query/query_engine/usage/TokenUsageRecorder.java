package com.nl2query.query_engine.usage;

/** Bound to one operation in one execution. Background work uses its own recorder or NONE. */
@FunctionalInterface
public interface TokenUsageRecorder {
    TokenUsageRecorder NONE = (provider, model, usage) -> {};

    // Records measured usage for a provider and model.
    void record(String provider, String model, TokenUsage usage);
}
