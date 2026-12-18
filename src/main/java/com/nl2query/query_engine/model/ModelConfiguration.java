package com.nl2query.query_engine.model;

import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.config.QueryEngineProperties.*;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.json.JsonMapper;

/** Bind protocols independently. No provider is selected by inspecting a model name. */
@Configuration(proxyBeanMethods = false)
public class ModelConfiguration {
    private final JsonMapper json;

    public ModelConfiguration(JsonMapper json) {
        this.json = json;
    }

    private ModelClient client(Endpoint endpoint) {
        return switch (endpoint.provider()) {
            case OPENAI_COMPATIBLE -> new OpenAiCompatibleClient(endpoint, json);
            case OLLAMA -> new OllamaClient(endpoint, json);
        };
    }

    @Bean
    public EmbeddingProvider embeddingProvider(QueryEngineProperties settings) {
        var config = settings.embedding();
        var client = client(config);
        return inputs -> client.embed(config, inputs);
    }

    @Bean
    public SqlGenerationProvider sqlGenerationProvider(QueryEngineProperties settings) {
        return textProvider(settings.generation());
    }

    public SqlGenerationProvider textProvider(Generation config) {
        var client = client(config);
        return (instructions, input) -> client.generate(config, instructions, input);
    }
}
