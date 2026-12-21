package com.nl2query.query_engine.model;

import com.nl2query.query_engine.config.QueryEngineProperties.*;
import com.nl2query.query_engine.model.ModelProviderRegistry.*;

import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

@Component
record OpenAiCompatibleFactory(JsonMapper json) implements EmbeddingFactory, GenerationFactory {
    // Identifies this factory as an OpenAI-compatible provider.
    public String providerId() {
        return Protocol.OPENAI_COMPATIBLE;
    }

    // Checks whether the settings satisfy this provider's configuration requirements.
    @Override
    public boolean configured(Endpoint config) {
        return config.configured() && config.key() != null && !config.key().isBlank();
    }

    // Creates the OpenAI-compatible client for embedding requests.
    public EmbeddingClient create(Embedding config) {
        var client = new OpenAiCompatibleClient(config, json);
        return inputs -> client.embed(config, inputs);
    }

    // Creates the OpenAI-compatible client for generation requests.
    public GenerationClient create(Generation config) {
        var client = new OpenAiCompatibleClient(config, json);
        return (instructions, input) -> client.generate(config, instructions, input);
    }
}
