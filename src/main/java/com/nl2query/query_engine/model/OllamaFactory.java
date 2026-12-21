package com.nl2query.query_engine.model;

import com.nl2query.query_engine.config.QueryEngineProperties.*;
import com.nl2query.query_engine.model.ModelProviderRegistry.*;

import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

@Component
record OllamaFactory(JsonMapper json) implements EmbeddingFactory, GenerationFactory {
    // Identifies this factory as the Ollama provider.
    public String providerId() {
        return Protocol.OLLAMA;
    }

    // Creates the Ollama client for embedding requests.
    public EmbeddingClient create(Embedding config) {
        var client = new OllamaClient(config, json);
        return inputs -> client.embed(config, inputs);
    }

    // Creates the Ollama client for generation requests.
    public GenerationClient create(Generation config) {
        var client = new OllamaClient(config, json);
        return (instructions, input) -> client.generate(config, instructions, input);
    }
}
