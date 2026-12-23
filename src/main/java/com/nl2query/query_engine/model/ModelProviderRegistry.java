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
        // Returns the ID this provider factory registers under.
        String providerId();
        // Checks whether the endpoint has the settings required to use this factory.
        default boolean configured(Endpoint config) { return config.configured(); }
    }

    public interface EmbeddingFactory extends Factory {
        // Creates an embedding client for the supplied settings.
        EmbeddingClient create(Embedding config);
    }

    public interface GenerationFactory extends Factory {
        // Creates a generation client for the supplied settings.
        GenerationClient create(Generation config);
    }

    @FunctionalInterface
    public interface EmbeddingClient {
        // Requests a batch of embeddings with provider metadata.
        ModelResponse<List<float[]>> embed(List<String> inputs);
    }

    @FunctionalInterface
    public interface GenerationClient {
        // Requests model output from system instructions and user input.
        ModelResponse<String> generate(String instructions, String input);

        default ModelResponse<GenerationOutput> observe(String instructions, String input) {
            var response = generate(instructions, input);
            return new ModelResponse<>(response.usage(), () -> new GenerationOutput(response.decode().get(), null));
        }
    }

    private final Map<String, EmbeddingFactory> embeddings;
    private final Map<String, GenerationFactory> generators;

    // Registers the available embedding and generation factories.
    public ModelProviderRegistry(List<EmbeddingFactory> embeddings, List<GenerationFactory> generators) {
        this.embeddings = index(embeddings);
        this.generators = index(generators);
    }

    // Indexes factories by normalized provider ID and rejects duplicates.
    private static <T extends Factory> Map<String, T> index(List<T> factories) {
        return factories.stream().collect(Collectors.toUnmodifiableMap(
                factory -> Protocol.normalize(factory.providerId()), Function.identity()));
    }

    // Finds the factory for the configured embedding provider.
    public EmbeddingFactory embedding(Embedding config) {
        return resolve(embeddings, config.provider(), "embedding");
    }

    // Finds the factory for the configured generation provider.
    public GenerationFactory generation(Generation config) {
        return resolve(generators, config.provider(), "generation");
    }

    // Resolves the provider factory or reports that its capability is unavailable.
    private static <T> T resolve(Map<String, T> factories, String id, String capability) {
        var factory = factories.get(id);
        if (factory == null) throw new IllegalArgumentException("Unsupported " + capability + " provider " + id);
        return factory;
    }
}
