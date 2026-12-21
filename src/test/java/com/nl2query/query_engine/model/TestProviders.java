package com.nl2query.query_engine.model;

import com.nl2query.query_engine.confidence.*;

import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

final class TestProviders {
    static OpenAiCompatibleFactory openAi(JsonMapper json) {
        return new OpenAiCompatibleFactory(json, new StructuredConfidenceScorer(
                Map.of(TokenGeometricMean.METHOD, new TokenGeometricMean()), TokenGeometricMean.METHOD));
    }

    static ModelConfiguration clients(JsonMapper json) {
        var openAi = openAi(json);
        var ollama = new OllamaFactory(json);
        return new ModelConfiguration(new ModelProviderRegistry(List.of(openAi, ollama), List.of(openAi, ollama)));
    }
}
