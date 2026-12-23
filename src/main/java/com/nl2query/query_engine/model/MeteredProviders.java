package com.nl2query.query_engine.model;

import com.nl2query.query_engine.config.QueryEngineProperties.*;
import com.nl2query.query_engine.model.ModelProviderRegistry.*;
import com.nl2query.query_engine.usage.*;

import java.util.function.Supplier;

/** Decorate each actual invocation. Only immutable configuration and the client are shared. */
final class MeteredProviders {
    // Keeps provider metering wrappers static.
    private MeteredProviders() {}

    // Wraps an embedding client to record usage for each call.
    static EmbeddingProvider embedding(Embedding config, EmbeddingClient client) {
        return (inputs, recorder) -> invoke(config, recorder, () -> client.embed(inputs));
    }

    // Wraps a generation client to record usage for each call.
    static SqlGenerationProvider generation(Generation config, GenerationClient client, boolean observe) {
        return new SqlGenerationProvider() {
            public String generate(String instructions, String input, TokenUsageRecorder recorder) {
                return invoke(config, recorder, () -> client.generate(instructions, input));
            }
            public GenerationOutput generateOutput(String instructions, String input, TokenUsageRecorder recorder) {
                if (!observe) return SqlGenerationProvider.super.generateOutput(instructions, input, recorder);
                return invoke(config, recorder, () -> client.observe(instructions, input));
            }
        };
    }

    // Records provider usage before decoding the response.
    private static <T> T invoke(Endpoint endpoint, TokenUsageRecorder recorder, Supplier<ModelResponse<T>> call) {
        ModelResponse<T> response;
        try {
            response = call.get();
        } catch (RuntimeException failure) {
            recorder.record(endpoint.provider(), endpoint.model(), TokenUsage.UNKNOWN);
            throw failure;
        }
        recorder.record(endpoint.provider(), endpoint.model(), response.usage());
        return response.decode().get();
    }
}
