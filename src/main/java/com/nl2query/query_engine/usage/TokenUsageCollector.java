package com.nl2query.query_engine.usage;

import com.nl2query.query_engine.usage.TokenUsageSummary.*;

import java.util.ArrayList;
import java.util.List;

/** Owned by a single synchronous query trace. Never shared between requests. */
public final class TokenUsageCollector {
    private final List<Call> calls = new ArrayList<>();
    private EmbeddingCache embeddingCache = EmbeddingCache.SKIPPED;

    public TokenUsageRecorder recorder(Operation operation) {
        return (provider, model, usage) -> calls.add(new Call(operation, provider, model, usage));
    }

    public void embeddingCache(EmbeddingCache outcome) {
        embeddingCache = outcome;
    }

    public TokenUsageSummary snapshot() {
        return TokenUsageSummary.from(embeddingCache, calls);
    }
}
