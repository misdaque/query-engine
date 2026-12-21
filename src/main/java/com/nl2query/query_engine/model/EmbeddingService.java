package com.nl2query.query_engine.model;

import com.github.benmanes.caffeine.cache.*;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.usage.TokenUsageRecorder;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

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

    // Configures the embedding provider and question cache.
    public EmbeddingService(QueryEngineProperties settings, EmbeddingProvider provider) {
        config = settings.embedding();
        this.provider = provider;
    }

    // Returns the vector literal for a question.
    public String question(String question) {
        return lookup(question, TokenUsageRecorder.NONE).vector();
    }

    public record QuestionEmbedding(String vector, boolean cacheHit) {}

    // Looks up a question vector and reports whether it came from the cache.
    public QuestionEmbedding lookup(String question, TokenUsageRecorder usage) {
        // Only the caller that runs Caffeine's atomic loader pays for the embedding.
        var loaded = new AtomicBoolean();
        String vector = questions.get(config.identity() + "\n" + question, key -> {
            loaded.set(true);
            return vectors(List.of(config.questionPrefix() + question), usage).getFirst();
        });
        return new QuestionEmbedding(vector, !loaded.get());
    }

    // Embeds a batch of schema documents in input order.
    public List<String> batch(List<String> input) {
        return vectors(input.stream().map(text -> config.documentPrefix() + text).toList(), TokenUsageRecorder.NONE);
    }

    // Calls the provider and converts its vectors to database literals.
    private List<String> vectors(List<String> input, TokenUsageRecorder usage) {
        var vectors = provider.embed(input, usage);
        if (vectors == null || vectors.size() != input.size())
            throw ApiException.unavailable("Embedding count");
        return vectors.stream().map(this::literal).toList();
    }

    // Validates vector dimensions and formats the vector for PostgreSQL.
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
