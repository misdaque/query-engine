package com.nl2query.query_engine.model;

import com.nl2query.query_engine.config.QueryEngineProperties.*;
import com.nl2query.query_engine.model.ModelProviderRegistry.*;

import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

@Component
record OpenAiCompatibleFactory(JsonMapper json) implements EmbeddingFactory, GenerationFactory {
    public String providerId() {
        return Protocol.OPENAI_COMPATIBLE;
    }

    @Override
    public boolean configured(Endpoint config) {
        return config.configured() && config.key() != null && !config.key().isBlank();
    }

    public EmbeddingClient create(Embedding config) {
        var client = new OpenAiCompatibleClient(config, json);
        return inputs -> client.embed(config, inputs);
    }

    public GenerationClient create(Generation config) {
        var client = new OpenAiCompatibleClient(config, json);
        return (instructions, input) -> client.generate(config, instructions, input);
    }
}
