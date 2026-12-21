package com.nl2query.query_engine.model;

import com.nl2query.query_engine.usage.TokenUsageRecorder;

import java.util.List;

/**
 * Defines the batch embedding operation. Implementations return one numeric vector per input text
 * in the same order as the request.
 */
public interface EmbeddingProvider {
    // Embeds the supplied inputs and reports any measured usage.
    List<float[]> embed(List<String> inputs, TokenUsageRecorder usage);

    // Embeds the supplied inputs without recording usage.
    default List<float[]> embed(List<String> inputs) {
        return embed(inputs, TokenUsageRecorder.NONE);
    }
}
