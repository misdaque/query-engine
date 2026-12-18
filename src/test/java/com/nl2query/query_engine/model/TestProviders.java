package com.nl2query.query_engine.model;

import tools.jackson.databind.json.JsonMapper;

import java.util.List;

final class TestProviders {
    static ModelConfiguration clients(JsonMapper json) {
        var openAi = new OpenAiCompatibleFactory(json);
        var ollama = new OllamaFactory(json);
        return new ModelConfiguration(new ModelProviderRegistry(List.of(openAi, ollama), List.of(openAi, ollama)));
    }
}
