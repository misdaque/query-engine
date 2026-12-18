package com.nl2query.query_engine.model;

import com.nl2query.query_engine.usage.TokenUsage;

import java.util.function.Supplier;

/** The HTTP call has completed. Decode its payload only after accounting for the response,
 * including refusals, truncation and invalid payloads. */
public record ModelResponse<T>(TokenUsage usage, Supplier<T> decode) {
    public ModelResponse {
        if (usage == null) usage = TokenUsage.UNKNOWN;
    }
}
