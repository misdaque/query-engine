package com.nl2query.query_engine.model;

import java.util.List;

/**
 * Defines the batch embedding operation. Implementations return one numeric vector per input text
 * in the same order as the request.
 */
public interface EmbeddingProvider {
    List<float[]> embed(List<String> inputs);
}
