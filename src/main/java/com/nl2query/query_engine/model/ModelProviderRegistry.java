package com.nl2query.query_engine.model;

import com.nl2query.query_engine.config.QueryEngineProperties.*;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Factories register independently for each capability. Instances are created at startup per role. */
@Component
public class ModelProviderRegistry {
    public interface Factory {
        String providerId();
        default boolean configured(Endpoint config) { return config.configured(); }
    }

    public interface EmbeddingFactory extends Factory {
        EmbeddingClient create(Embedding config);
    }

    public interface GenerationFactory extends Factory {
        GenerationClient create(Generation config);
    }

    @FunctionalInterface
    public interface EmbeddingClient {
        ModelResponse<List<float[]>> embed(List<String> inputs);
    }

    @FunctionalInterface
    public interface GenerationClient {
        ModelResponse<String> generate(String instructions, String input);
    }

    private final Map<String, EmbeddingFactory> embeddings;
    private final Map<String, GenerationFactory> generators;

    public ModelProviderRegistry(List<EmbeddingFactory> embeddings, List<GenerationFactory> generators) {
        this.embeddings = index(embeddings);
        this.generators = index(generators);
    }

    private static <T extends Factory> Map<String, T> index(List<T> factories) {
        return factories.stream().collect(Collectors.toUnmodifiableMap(
                factory -> Protocol.normalize(factory.providerId()), Function.identity()));
    }

    public EmbeddingFactory embedding(Embedding config) {
        return resolve(embeddings, config.provider(), "embedding");
    }

    public GenerationFactory generation(Generation config) {
        return resolve(generators, config.provider(), "generation");
    }

    private static <T> T resolve(Map<String, T> factories, String id, String capability) {
        var factory = factories.get(id);
        if (factory == null) throw new IllegalArgumentException("Unsupported " + capability + " provider " + id);
        return factory;
    }
}
