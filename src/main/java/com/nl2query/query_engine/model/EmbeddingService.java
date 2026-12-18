package com.nl2query.query_engine.model;

import com.github.benmanes.caffeine.cache.*;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;

/**
 * Requests embeddings for schema chunks and questions, checks vector dimensions and numeric
 * validity, and formats vectors for pgvector. Caffeine caches repeated question embeddings by
 * model identity and question text.
 */
@Service
public class EmbeddingService {
    private final Cache<String, String> questions =
            Caffeine.newBuilder().maximumSize(2000).expireAfterWrite(Duration.ofHours(24)).build();
    private final QueryEngineProperties.Embedding config;
    private final EmbeddingProvider provider;

    public EmbeddingService(QueryEngineProperties settings, EmbeddingProvider provider) {
        config = settings.embedding();
        this.provider = provider;
    }

    public String question(String question) {
        return questions.get(
                config.identity() + "\n" + question, key -> vectors(List.of(config.questionPrefix() + question)).getFirst());
    }

    public List<String> batch(List<String> input) {
        return vectors(input.stream().map(text -> config.documentPrefix() + text).toList());
    }

    private List<String> vectors(List<String> input) {
        var vectors = provider.embed(input);
        if (vectors == null || vectors.size() != input.size())
            throw ApiException.unavailable("Embedding count");
        return vectors.stream().map(this::literal).toList();
    }

    private String literal(float[] vector) {
        if (vector == null || vector.length != config.dimensions())
            throw ApiException.unavailable("Embedding dimension mismatch");
        boolean nonzero = false;
        for (float value : vector) {
            if (!Float.isFinite(value)) throw ApiException.unavailable("Invalid embedding");
            nonzero |= value != 0;
        }
        if (!nonzero) throw ApiException.unavailable("Zero embedding");
        return Arrays.toString(vector);
    }
}
